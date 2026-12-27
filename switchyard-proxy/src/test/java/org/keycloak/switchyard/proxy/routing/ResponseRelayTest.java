// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.URL;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.codec.http2.Http2StreamChannelBootstrap;
import io.netty.handler.codec.http2.Http2StreamFrame;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.proxy.ProxyRoleProfile;

/** R-PRX-166: a response of known length ends with its last data frame, not with a separate empty one. */
@QuarkusTest
@TestProfile(ProxyRoleProfile.class)
class ResponseRelayTest {

    private static Vertx vertx;
    private static HttpServer blue;

    @TestHTTPResource
    URL publicUrl;

    @BeforeAll
    static void start() throws Exception {
        vertx = Vertx.vertx();
        blue = vertx.createHttpServer().requestHandler(request -> {
            var response = request.response();
            switch (request.path()) {
                case "/pieces" -> {
                    response.putHeader("Content-Length", "10").write("hello");
                    vertx.setTimer(50, t -> response.end("world"));
                }
                case "/chunked" -> {
                    response.setChunked(true).write("hello");
                    vertx.setTimer(50, t -> response.end("world"));
                }
                case "/empty" -> response.putHeader("Content-Length", "0").end();
                default -> response.setStatusCode(404).end();
            }
        }).listen(18081).toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    @AfterAll
    static void stop() throws Exception {
        blue.close().toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
        vertx.close().toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    @Test
    void lastPieceEndsTheStream() throws Exception {
        List<String> frames = frames("GET", "/pieces");
        assertEquals("HEADERS 200", frames.get(0));
        assertEquals("DATA 5", frames.get(1));
        assertEquals("DATA 5 END_STREAM", frames.get(2));
        assertEquals(3, frames.size(), frames.toString());
    }

    @Test
    void emptyBodyEndsWithTheHeaders() throws Exception {
        assertEquals(List.of("HEADERS 200 END_STREAM"), frames("GET", "/empty"));
    }

    @Test
    void headEndsWithTheHeaders() throws Exception {
        assertEquals(List.of("HEADERS 200 END_STREAM"), frames("HEAD", "/pieces"));
    }

    @Test
    void bodyOfUnknownLengthArrivesWhole() throws Exception {
        List<String> frames = frames("GET", "/chunked");
        assertEquals("HEADERS 200", frames.get(0));
        assertEquals(10, frames.stream().filter(f -> f.startsWith("DATA "))
                .mapToInt(f -> Integer.parseInt(f.split(" ")[1])).sum(), frames.toString());
        assertEquals(true, frames.get(frames.size() - 1).endsWith("END_STREAM"));
    }

    /** Sends one request over cleartext HTTP/2 and returns the frames of its response. */
    private List<String> frames(String method, String path) throws Exception {
        EventLoopGroup group = new NioEventLoopGroup(1);
        try {
            List<String> frames = new CopyOnWriteArrayList<>();
            CompletableFuture<Void> ended = new CompletableFuture<>();
            Channel channel = new Bootstrap().group(group).channel(NioSocketChannel.class).handler(new ChannelInitializer<Channel>() {
                @Override
                protected void initChannel(Channel ch) {
                    ch.pipeline().addLast(Http2FrameCodecBuilder.forClient().build(), new Http2MultiplexHandler(new ChannelInboundHandlerAdapter()));
                }
            }).connect("localhost", publicUrl.getPort()).sync().channel();
            Http2StreamChannel stream = new Http2StreamChannelBootstrap(channel).handler(new SimpleChannelInboundHandler<Http2StreamFrame>() {
                @Override
                protected void channelRead0(ChannelHandlerContext ctx, Http2StreamFrame frame) {
                    boolean end;
                    if (frame instanceof Http2HeadersFrame headers) {
                        end = headers.isEndStream();
                        frames.add("HEADERS " + headers.headers().status() + (end ? " END_STREAM" : ""));
                    } else if (frame instanceof Http2DataFrame data) {
                        end = data.isEndStream();
                        frames.add("DATA " + data.content().readableBytes() + (end ? " END_STREAM" : ""));
                    } else {
                        return;
                    }
                    if (end) {
                        ended.complete(null);
                    }
                }
            }).open().sync().getNow();
            var headers = new DefaultHttp2Headers().method(method).path(path).scheme("http").authority("localhost:" + publicUrl.getPort());
            stream.writeAndFlush(new DefaultHttp2HeadersFrame(headers, true)).sync();
            ended.get(20, TimeUnit.SECONDS);
            channel.close().sync();
            return frames;
        } finally {
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        }
    }
}
