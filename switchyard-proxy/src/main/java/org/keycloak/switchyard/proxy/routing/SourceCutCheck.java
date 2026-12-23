// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CutPage;
import org.keycloak.switchyard.common.CutPage.Blocker;

/**
 * Checks a fixed source cut for a switch (R-PRX-156, R-PRX-159, D-359): walks the cut's blockers page by page from the source's current
 * outbox, never from the counts in node reports (R-TST-38). A blocker in flight whose exact attempt the pinned queue admitted joins the
 * delivery wait, even when the source missed the {@code queued} reply, and the walk continues past it to find other blockers (R-TST-43).
 * Anything else blocks: a group not yet sent, a dead letter, a group in another queue, another attempt or one the queue did not admit. A
 * closed cut, a failed read or a walk longer than its page limit never counts as clear. Staged until T-430 and T-432 wire it to the
 * switch, with the source's routes as {@link Pages} and the outcome ledger as {@link Admissions}.
 */
public final class SourceCutCheck {

    private SourceCutCheck() {
    }

    /** The pages of one cut, read from its source with the pinned queue; a failed stage is an unavailable source. */
    @FunctionalInterface
    public interface Pages {
        CompletionStage<CutPage> after(String obligationId);
    }

    /** The controller's admission records for the pinned queue. */
    @FunctionalInterface
    public interface Admissions {
        /** Whether the pinned queue admitted this attempt of the obligation and holds no negative outcome for it. */
        boolean admitted(ClusterName source, String realmId, String epoch, UUID attemptId, String obligationId);
    }

    public enum Outcome {
        /** Nothing outstanding: no blocker, or only admitted attempts, which the switch waits for as {@link Result#joined()}. */
        CLEAR,
        /** A blocker that the switch must not pass. */
        BLOCKED,
        /** The cut is no longer open; take a new one. */
        INVALID,
        /** The source did not answer. */
        UNAVAILABLE,
        /** The blockers did not fit the page limit. */
        INCOMPLETE
    }

    /**
     * @param joined  the admitted attempts in flight, whose delivery the switch waits for
     * @param blocker the first blocker that is not admitted, for {@code BLOCKED}
     * @param reason  why the source did not answer, for {@code UNAVAILABLE}
     */
    public record Result(Outcome outcome, List<Blocker> joined, Blocker blocker, String reason) {

        public Result {
            joined = List.copyOf(joined);
        }

        static Result of(Outcome outcome) {
            return new Result(outcome, List.of(), null, null);
        }
    }

    /** Walks at most {@code maxPages} pages of the cut that {@code source} took for {@code epoch}. */
    public static CompletionStage<Result> walk(ClusterName source, String epoch, Pages pages, Admissions admissions, int maxPages) {
        return walk(source, epoch, pages, admissions, null, maxPages, new ArrayList<>());
    }

    private static CompletionStage<Result> walk(ClusterName source, String epoch, Pages pages, Admissions admissions, String after, int left,
            List<Blocker> joined) {
        if (left == 0) {
            return CompletableFuture.completedFuture(Result.of(Outcome.INCOMPLETE));
        }
        CompletionStage<CutPage> read;
        try {
            read = pages.after(after);
        } catch (RuntimeException e) {
            return CompletableFuture.completedFuture(new Result(Outcome.UNAVAILABLE, List.of(), null, e.toString()));
        }
        return read.handle((page, failure) -> {
            if (failure != null || page == null) {
                return CompletableFuture.completedFuture(new Result(Outcome.UNAVAILABLE, List.of(), null, String.valueOf(failure)));
            }
            if (!page.open()) {
                return CompletableFuture.completedFuture(Result.of(Outcome.INVALID));
            }
            for (Blocker blocker : page.blockers()) {
                if (!admitted(source, epoch, blocker, admissions)) {
                    return CompletableFuture.completedFuture(new Result(Outcome.BLOCKED, joined, blocker, null));
                }
                joined.add(blocker);
            }
            if (page.next() == null) {
                return CompletableFuture.completedFuture(new Result(Outcome.CLEAR, joined, null, null));
            }
            return walk(source, epoch, pages, admissions, page.next(), left - 1, joined);
        }).thenCompose(stage -> stage);
    }

    private static boolean admitted(ClusterName source, String epoch, Blocker blocker, Admissions admissions) {
        if (blocker.state() != CutPage.State.IN_FLIGHT || blocker.attemptId() == null) {
            return false;
        }
        UUID attempt;
        try {
            attempt = UUID.fromString(blocker.attemptId());
        } catch (IllegalArgumentException e) {
            return false;
        }
        return admissions.admitted(source, blocker.realmId(), epoch, attempt, blocker.obligationId());
    }
}
