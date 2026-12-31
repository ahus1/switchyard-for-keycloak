// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.keycloak.switchyard.proxy.ManagementRoutes.escape;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.CacheClusterSummary;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.ingestion.CloneBarrier;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.queue.TargetStats;
import org.keycloak.switchyard.proxy.routing.Cutover;
import org.keycloak.switchyard.proxy.state.ControllerState;
import org.keycloak.switchyard.proxy.state.ControllerStatus;

/**
 * The status page's two server-selected views, the overview and the diagnostics (R-STA-2, R-STA-3, D-84).
 * Each view is a fixed template with every value escaped, and no version, error, control, node or proxy identity;
 * the view and the refresh are in the link, never in a script or in the browser, so a refresh keeps the view.
 */
final class StatusPage {

    private static final String SPILL_FAULT_REMEDY = "inspect the controller's log, correct the cause, then restart the controller; the clusters send the unread batches again.";

    private static final String HOMEPAGE = "https://github.com/ahus1/switchyard-for-keycloak";
    private static final String LOGO_PATH = "/switchyard-compact.svg";

    private static final String STYLE = """
            <style>:root{--bg:#fff;--fg:#1f2328;--link:#0969da;--pre:transparent;--border:#d0d7de;--ok:#1a7f37;--attention:#9a6700;--problem:#cf222e}\
            @media (prefers-color-scheme:dark){:root{--bg:#0d1117;--fg:#e6edf3;--link:#58a6ff;--pre:#161b22;--border:#30363d;--ok:#3fb950;--attention:#d29922;--problem:#ff7b72}}\
            html{color-scheme:light dark;background:var(--bg)}body{background:var(--bg);color:var(--fg);font-family:sans-serif;margin:0 auto;padding:1em;max-width:80em}a{color:var(--link)}\
            pre{background:var(--pre);white-space:pre-wrap;word-wrap:break-word;overflow-wrap:anywhere}th,td{text-align:left;padding:.2em 1em .2em 0;vertical-align:top}caption{text-align:left;font-weight:bold;padding:.4em 0}\
            header{display:flex;flex-wrap:wrap;align-items:center;gap:1em}header h1{margin:0;font-size:1.5em}.logo img{display:block;max-width:100%;height:auto}\
            nav{display:flex;flex-wrap:wrap;gap:1em;margin:.8em 0}nav a[aria-current]{color:var(--fg);font-weight:bold;text-decoration:none}\
            .cards{display:grid;grid-template-columns:repeat(auto-fit,minmax(15em,1fr));gap:1em;margin:1em 0}.card{border:1px solid var(--border);border-radius:.5em;padding:.2em 1em .6em}\
            .card h3{margin:.6em 0 .2em;font-size:1em}.card p{margin:.2em 0}.scroll{overflow-x:auto}section{margin:1.5em 0}\
            .OK{color:var(--ok)}.Attention{color:var(--attention)}.Problem{color:var(--problem)}</style></head>
            """;

    enum View { OVERVIEW, DIAGNOSTICS }

    /** What the page needs of one cluster. */
    record Cluster(ClusterName name, String url, boolean ready, String reported, TargetStats stats, ManagementRoutes.Verdict verdict,
            SwitchyardEventStore.QueueAdmission admission, StatusResponse.Rates rates, List<CacheClusterSummary> nodes, ReplicationSection.Cluster replication) {
    }

    /**
     * What the page needs of the proxy; {@code controller} and {@code preflight} are null while unknown, {@code spillOffMemorySize} is the memory size
     * of each queue while the spill is off and null while it is on.
     */
    record Model(Mode mode, CaptureState capture, CaptureRoute route, Cutover cutover, ControllerStatus.View controller,
            ManagementRoutes.Level overall, List<Cluster> clusters, List<Advice.Step> advice, Advice.NextSwitch nextSwitch, CloneBarrier.Readiness cloneReadiness,
            Preflight.Result preflight, Instant now,
            Map<ClusterName, Long> pending, Long spillOffMemorySize) {
    }

    private StatusPage() {
    }

    /** Anything but {@code diagnostics} is the overview, and the value is never echoed. */
    static View view(String parameter) {
        return "diagnostics".equals(parameter) ? View.DIAGNOSTICS : View.OVERVIEW;
    }

    static String href(View view, boolean refreshOff, String fragment) {
        var query = new ArrayList<String>();
        if (view == View.DIAGNOSTICS) {
            query.add("view=diagnostics");
        }
        if (refreshOff) {
            query.add("refresh=off");
        }
        return "/" + (query.isEmpty() ? "" : "?" + String.join("&amp;", query)) + (fragment == null ? "" : "#" + fragment);
    }

    static String html(View view, boolean refreshOff, Model m) {
        var page = new StringBuilder("""
                <!DOCTYPE html>
                <html lang="en"><head><meta charset="utf-8"><meta name="color-scheme" content="light dark"><meta name="viewport" content="width=device-width, initial-scale=1"><link rel="icon" type="image/svg+xml" href="/favicon.svg"><title>Switchyard</title>
                """);
        if (!refreshOff) {
            int refresh = m.controller() != null && acks(m.controller()).applying() > 0 ? 1 : m.mode().draining() ? 2 : 10;
            page.append("<meta http-equiv=\"refresh\" content=\"").append(refresh).append("\">\n");
        }
        page.append(STYLE).append("<body>\n");
        page.append("<header><a class=\"logo\" href=\"").append(HOMEPAGE).append("\"><img src=\"").append(LOGO_PATH)
                .append("\" alt=\"Switchyard for Keycloak\" width=\"240\" height=\"67\"></a><h1>Switchyard for Keycloak</h1></header>\n");
        page.append("<nav aria-label=\"Views\">").append(navLink(View.OVERVIEW, view, refreshOff, "Overview"))
                .append(navLink(View.DIAGNOSTICS, view, refreshOff, "Diagnostics")).append("</nav>\n");
        page.append("<p>Read at ").append(m.now().truncatedTo(ChronoUnit.SECONDS)).append(" - ")
                .append(refreshOff ? "<a href=\"" + href(view, false, null) + "\">Turn refresh on</a>"
                        : "<a href=\"" + href(view, true, null) + "\">Turn refresh off</a>")
                .append("</p>\n");
        if (view == View.DIAGNOSTICS) {
            diagnostics(page, m, refreshOff);
        } else {
            overview(page, m, refreshOff);
        }
        page.append("<p>Details are in the authenticated status JSON at <code>/q/switchyard/status</code>.</p>\n");
        page.append("<p><a href=\"").append(HOMEPAGE).append("\">Switchyard on GitHub</a></p>\n</body></html>\n");
        return page.toString();
    }

    private static String navLink(View target, View current, boolean refreshOff, String label) {
        return "<a href=\"" + href(target, refreshOff, null) + "\"" + (target == current ? " aria-current=\"page\"" : "") + ">" + label + "</a>";
    }

    // ---- overview

    private static void overview(StringBuilder page, Model m, boolean refreshOff) {
        stateAndAttention(page, m);

        nextStep(page, m, refreshOff);

        page.append("<section id=\"clusters\">\n<h2>Clusters</h2>\n<div class=\"scroll\"><table><caption>BLUE and GREEN compared; the verdict is the migration status of the cluster</caption>"
                + "<tr><th>Cluster</th><th>Ready</th><th>Capture state</th><th>Pending batches</th><th>Queue</th><th>Nodes</th><th>Outbox</th><th>Verdict</th></tr>\n");
        for (Cluster c : m.clusters()) {
            page.append("<tr><td>").append(escape(c.name().name())).append("</td><td>").append(c.ready() ? "yes" : "no")
                    .append("</td><td>").append(escape(c.reported())).append("</td><td>").append(c.stats().pending())
                    .append("</td><td>").append(queueCell(c, m.now())).append("</td><td>").append(nodesCell(c.nodes())).append("</td><td>").append(outboxSummary(c, m.now()))
                    .append("</td><td>").append(c.verdict().html()).append("</td></tr>\n");
        }
        page.append("</table></div>\n<p>Pending batches are in the controller's queue; the outbox holds what a node could not send. The URLs and the counters are in the <a href=\"")
                .append(href(View.DIAGNOSTICS, refreshOff, "clusters")).append("\">diagnostics</a>.</p>\n</section>\n");

        page.append("<section id=\"preflight\">\n<h2>Preflight check</h2>\n");
        Preflight.Result result = m.preflight();
        if (result == null) {
            page.append("<p>Not run since the controller started. <a href=\"")
                    .append(href(View.DIAGNOSTICS, refreshOff, "preflight")).append("\">Preflight command</a>.</p>\n");
        } else {
            long findings = preflightItems(result).size();
            Instant at = result.at().truncatedTo(ChronoUnit.SECONDS);
            page.append("<p><strong>").append(findings == 0 ? "All checks passed" : findings + (findings == 1 ? " check needs" : " checks need") + " attention")
                    .append("</strong>. Last checked <time datetime=\"").append(at).append("\" title=\"").append(at).append("\">")
                    .append(age(Duration.between(result.at(), m.now()))).append(" ago</time>. <a href=\"")
                    .append(href(View.DIAGNOSTICS, refreshOff, "preflight")).append("\">Details</a>.</p>\n");
        }
        page.append("</section>\n");
    }

    /** What both views start with: the desired state and what needs attention now, so no view hides a migration-critical observation. */
    private static void stateAndAttention(StringBuilder page, Model m) {
        var notices = notices(m);
        var level = m.overall();
        for (Notice n : notices) {
            if (n.level().compareTo(level) > 0) {
                level = n.level();
            }
        }
        page.append("<section id=\"state\">\n<h2>State</h2>\n"
                + "<p>Desired state and migration checks, not end-to-end availability.</p>\n<div class=\"cards\">\n");
        card(page, "Migration status", "<p>" + new ManagementRoutes.Verdict(m.overall()).html() + "</p>"
                + (level == m.overall() ? "" : "<p>With the notices below: " + new ManagementRoutes.Verdict(level).html() + "</p>"));
        card(page, "Desired mode", "<p><strong>" + escape(m.mode().name()) + "</strong></p>" + cutoverNote(m.cutover())
                + "<p>Chosen capture route: " + escape(m.route() == null ? "unknown" : m.route().wireValue()) + "</p>");
        card(page, "Desired capture", "<p>Desired capture state: <strong>" + escape(m.capture() == null ? "unknown" : m.capture().name()) + "</strong></p>");
        card(page, "Freeze and proxies", controllerCard(m.controller()));
        page.append("</div>\n</section>\n");

        if (notices.isEmpty()) {
            return;
        }
        page.append("<section id=\"attention\">\n<h2>Problems and attention</h2>\n<ul>\n");
        notices.forEach(n -> page.append("<li><strong class=\"").append(n.level()).append("\">").append(n.level()).append("</strong> ").append(escape(n.text())).append("</li>\n"));
        page.append("</ul>\n</section>\n");
    }

    private static void card(StringBuilder page, String title, String body) {
        page.append("<div class=\"card\"><h3>").append(title).append("</h3>").append(body).append("</div>\n");
    }

    private static String cutoverNote(Cutover cutover) {
        if (cutover == null) {
            return "";
        }
        var text = new StringBuilder("<p>Switch from ").append(cutover.from()).append(" to ").append(cutover.to()).append(": ");
        if (cutover.millisLeft() != null) {
            text.append("draining, ").append(Math.max(0, cutover.millisLeft() / 1000)).append(" s left");
        } else if ("CLOSING".equals(cutover.step())) {
            text.append("closing, waiting for ").append(cutover.requestsInFlight()).append(" requests in flight to ").append(cutover.from())
                    .append(" and ").append(cutover.pendingBatches()).append(" batches queued for ").append(cutover.to());
        } else {
            text.append("draining, no deadline");
        }
        return text.append("</p>").toString();
    }

    /** {@code applying} are the active proxies behind a desired version younger than {@link ControllerStatus#APPLYING}, which they acknowledge with their next poll. */
    private record Acks(long active, long acknowledged, long applying, long behind, long none) {
    }

    private static Acks acks(ControllerStatus.View view) {
        long active = 0;
        long acknowledged = 0;
        long applying = 0;
        long behind = 0;
        boolean recent = view.desiredAgeMillis() < ControllerStatus.APPLYING.toMillis();
        long none = 0;
        for (ControllerStatus.Proxy p : view.proxies()) {
            if (p.state() != ControllerState.MemberState.ACTIVE) {
                continue;
            }
            active++;
            if (p.appliedVersion() == null) {
                none++;
            } else if (p.appliedVersion() >= view.desiredVersion()) {
                acknowledged++;
            } else if (recent) {
                applying++;
            } else {
                behind++;
            }
        }
        return new Acks(active, acknowledged, applying, behind, none);
    }

    private static String freezeText(ControllerStatus.Freeze freeze) {
        return switch (freeze) {
            case NOT_FROZEN -> "not frozen";
            case FREEZING -> "freezing: not every active proxy confirmed it, so writes may not be refused everywhere yet";
            case FROZEN -> "frozen: every active known proxy confirmed it";
        };
    }

    private static String controllerCard(ControllerStatus.View view) {
        if (view == null) {
            return "<p>Write freeze: unknown</p><p>Proxies: none known</p>";
        }
        Acks a = acks(view);
        boolean current = a.active() > 0 && a.acknowledged() + a.applying() == a.active() && view.disconnected() == 0
                && view.proxies().stream().filter(p -> p.state() == ControllerState.MemberState.ACTIVE)
                        .allMatch(p -> p.counters().availability() == ControllerStatus.Availability.CURRENT);
        var freeze = switch (view.freeze()) {
            case NOT_FROZEN -> "not frozen";
            case FREEZING -> "freezing";
            case FROZEN -> "frozen";
        };
        var html = new StringBuilder("<p>Write freeze: <strong>").append(freeze).append("</strong></p>");
        String applying = a.applying() + " applying the latest change";
        String text;
        if (current) {
            text = a.applying() == 0 ? a.active() + " up to date" : a.acknowledged() == 0 ? applying : a.acknowledged() + " up to date, " + applying;
        } else {
            text = a.acknowledged() + " of " + a.active() + " acknowledged" + (a.applying() == 0 ? "" : ", " + applying);
        }
        html.append("<p>Proxies: <strong>").append(text).append("</strong></p>");
        return html.toString();
    }

    private record Notice(ManagementRoutes.Level level, String text) {
    }

    private static List<Notice> notices(Model m) {
        var problems = new LinkedHashSet<Notice>();
        var attention = new LinkedHashSet<Notice>();
        for (Cluster c : m.clusters()) {
            String name = c.name().name();
            var verdict = c.verdict();
            if (verdict.level() == ManagementRoutes.Level.Problem) {
                problems.add(new Notice(ManagementRoutes.Level.Problem, name + ": " + verdict.reason()));
            } else if (verdict.level() == ManagementRoutes.Level.Attention) {
                attention.add(new Notice(ManagementRoutes.Level.Attention, name + ": " + verdict.reason()));
            }
            var outbox = c.replication().outbox();
            if (outbox.deadLetters()) {
                long count = outbox.counts().deadLetters();
                String when = outbox.state() == OutboxStatus.State.STALE ? " (last reported; the cluster does not answer now)" : "";
                problems.add(new Notice(ManagementRoutes.Level.Problem, name + ": " + count + (count == 1 ? " dead letter" : " dead letters") + " in the outbox" + when));
            }
            if (c.stats().spillFault() != null) {
                problems.add(new Notice(ManagementRoutes.Level.Problem, name + ": its spill cannot be read, so the controller delivers nothing to it: " + SPILL_FAULT_REMEDY));
            }
        }
        var controller = m.controller();
        if (controller != null) {
            for (ControllerStatus.Warning warning : controller.warnings()) {
                attention.add(new Notice(ManagementRoutes.Level.Attention, switch (warning) {
                    case RULES_DIFFER -> "Coordination: the rules that some proxies applied differ from the rules in force, or the controller does not know them yet.";
                    case FREEZE_RELEASE_UNACKNOWLEDGED -> "Coordination: " + controller.releasePending().size()
                            + " proxies have not confirmed the release of the freeze, so they may still refuse writes.";
                    case RETURN_UNACKNOWLEDGED -> "Coordination: " + (controller.returnBarrier() == null ? 0 : controller.returnBarrier().waitingFor().size())
                            + " proxies have not applied the return from the drain, so recording cannot stop.";
                    case PROXY_LOST_CONTACT -> "Coordination: " + controller.disconnected()
                            + " active proxies lost contact with the controller; they may still serve, and a timeout does not show that one stopped.";
                }));
            }
            var sampling = controller.sampling();
            Acks acks = acks(controller);
            if (acks.active() == 0) {
                attention.add(new Notice(ManagementRoutes.Level.Attention, "No active proxies are known; routing is not confirmed."));
            }
            if (acks.behind() + acks.none() > 0) {
                attention.add(new Notice(ManagementRoutes.Level.Attention, "Coordination: " + (acks.behind() + acks.none()) + " of " + acks.active()
                        + " active proxies have not acknowledged the desired state (" + acks.behind() + " behind, " + acks.none()
                        + " not since the controller started), so the desired mode and capture may not be in force everywhere."));
            }
            if (controller.freeze() == ControllerStatus.Freeze.FREEZING) {
                attention.add(new Notice(ManagementRoutes.Level.Attention, "Coordination: the freeze is not confirmed by every active proxy yet."));
            }
            if (sampling.unavailable() > 0 || sampling.stale() > 0) {
                attention.add(new Notice(ManagementRoutes.Level.Attention, "Write counts: " + sampling.unavailable() + " proxies have not reported and "
                        + sampling.stale() + " show the counts they last reported, so the totals of the diagnostics may be incomplete."));
            }
            var unknown = ControllerStatus.unknownWrites(controller);
            if (unknown != null) {
                long sum = unknown.values().stream().mapToLong(Long::longValue).sum();
                if (sum > 0) {
                    attention.add(new Notice(ManagementRoutes.Level.Attention, "Historical observation: the proxies that reported counted " + sum
                            + " unknown writes since each of them started; the diagnostics show their scope."));
                }
            }
        }
        var all = new ArrayList<Notice>(problems);
        all.addAll(attention);
        return all;
    }

    private static void nextStep(StringBuilder page, Model m, boolean refreshOff) {
        page.append("<section id=\"next\">\n<h2>Next step and blockers</h2>\n");
        nextSwitch(page, m, refreshOff);
        var steps = m.advice();
        Advice.Step first = steps.stream().filter(s -> s.doableAt(m.now())).findFirst().orElse(steps.isEmpty() ? null : steps.get(0));
        if (first == null) {
            page.append("<p>The controller has no advice now.</p>\n");
        } else {
            boolean doable = first.doableAt(m.now());
            page.append("<p><strong>").append(doable ? "Next step" : "Next step, not possible yet").append(":</strong> ")
                    .append(escape(Advice.sentence(first, c -> m.pending().get(c), m.now()))).append("</p>\n");
            var others = steps.stream().filter(s -> s != first).toList();
            if (!others.isEmpty()) {
                page.append("<p>Alternatives and later steps:</p>\n<ul>\n");
                others.forEach(s -> page.append("<li>").append(escape(Advice.sentence(s, c -> m.pending().get(c), m.now()))).append("</li>\n"));
                page.append("</ul>\n");
            }
        }
        page.append("<p>The commands are in the <a href=\"").append(href(View.DIAGNOSTICS, refreshOff, "advice")).append("\">diagnostics</a>.</p>\n</section>\n");
    }

    /** Which cluster serves users and whether the next switch can be requested now, from the same prerequisites as the request (R-STA-44). */
    private static void nextSwitch(StringBuilder page, Model m, boolean refreshOff) {
        var next = m.nextSwitch();
        if (next == null) {
            return;
        }
        String what = next.kind() == Advice.SwitchKind.ROLLBACK ? "Rollback" : "Switch";
        page.append("<p><strong>");
        if (next.readiness() == Advice.Readiness.IN_PROGRESS) {
            page.append(what).append(" from ").append(next.from().name()).append(" to ").append(next.to().name()).append(" in progress.</strong></p>\n");
            return;
        }
        String verdict = switch (next.readiness()) {
            case READY -> "ready to request";
            case CATCHING_UP -> "catching up";
            case BLOCKED -> "blocked";
            default -> "unknown";
        };
        page.append(next.from().name()).append(" serves users. ").append(what).append(" to ").append(next.to().name()).append(": ").append(verdict).append(".</strong>");
        var reasons = new ArrayList<String>();
        next.blockedBy().forEach(b -> reasons.add(Advice.blockerText(b, c -> m.pending().getOrDefault(c, 0L))));
        if (next.readiness() == Advice.Readiness.UNKNOWN) {
            reasons.add("the outbox of a cluster has not been reported recently, so the controller cannot tell");
        }
        if (!reasons.isEmpty()) {
            page.append(" ").append(escape(capitalize(String.join(", ", reasons)))).append(".");
        }
        if (next.readiness() == Advice.Readiness.READY) {
            page.append(" The request checks again before it switches.");
        }
        page.append(" <a href=\"").append(href(View.DIAGNOSTICS, refreshOff, "replication")).append("\">Evidence</a></p>\n");
        var clone = m.advice().stream().filter(s -> s.code() == StatusCode.CLONE_DATABASE).findFirst();
        if (clone.isPresent() && m.cloneReadiness() != null) {
            page.append("<p>Clone: ").append(escape(cloneProgress(clone.get().cluster(), m.cloneReadiness()))).append(".</p>\n");
        }
    }

    /** How far the database of {@code source} is from ready to clone, as counts and the phase only, never a member or cache-cluster name (R-STA-13, R-STA-42). */
    static String cloneProgress(ClusterName source, CloneBarrier.Readiness readiness) {
        String name = source.name();
        return switch (readiness.phase()) {
            case WAITING_FOR_MEMBERS -> readiness.known() == null
                    ? "the membership of " + name + " is unknown, so Switchyard waits until every node reports that it records"
                    : readiness.confirmed() + " of " + readiness.known() + " nodes of " + name + " confirm that they record";
            case WAITING_FOR_NO_VIEW_INTERVAL -> "the nodes of " + name + " report no cache-cluster view, so Switchyard waits one capture refresh interval after the wake";
            case WAITING_FOR_DATABASE -> "waiting for the database transactions of " + name + " from before the wake to end"
                    + (readiness.oldestTransactionMillis() == null ? "" : "; the oldest is " + age(Duration.ofMillis(readiness.oldestTransactionMillis())) + " old");
            case MARKING -> "Switchyard marks the database of " + name + " ready to clone";
            case READY -> "the database of " + name + " is ready to clone";
            case REFUSED -> "Switchyard cannot mark the database of " + name + " ready to clone; the authenticated status JSON says why";
        };
    }

    private static String capitalize(String text) {
        return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }

    private static String outboxSummary(Cluster c, Instant now) {
        var outbox = c.replication().outbox();
        var cells = ReplicationSection.outboxCells(outbox, now.toEpochMilli());
        return switch (outbox.state()) {
            case UNAVAILABLE -> "unavailable";
            case REPORTED -> cells.get(0) + " pending, " + cells.get(1) + " dead letters"
                    + (outbox.counts().isEmpty() ? "" : ", oldest " + cells.get(2));
            case STALE -> outbox.counts().isEmpty() ? "unavailable"
                    : "unavailable, last reported " + outbox.counts().pending() + " pending, " + outbox.counts().deadLetters() + " dead letters";
        };
    }

    private static String age(Duration duration) {
        long seconds = Math.max(0, duration.toSeconds());
        return seconds < 120 ? seconds + " s" : seconds < 7200 ? seconds / 60 + " min" : seconds / 3600 + " h";
    }

    /** Whether the queue accepts batches, since when it refuses or that it refused during the interval of the rates, and the rates beside it (R-STA-51, R-STA-52). */
    private static String queueCell(Cluster c, Instant now) {
        var admission = c.admission();
        var cell = new StringBuilder();
        if (!admission.accepting()) {
            cell.append("refusing batches");
            if (admission.refusingSince() != null) {
                cell.append(" since ").append(Math.max(0, Duration.between(admission.refusingSince(), now).toSeconds())).append(" s");
            }
        } else {
            cell.append("accepting batches");
            if (admission.lastRefusal() != null && Duration.between(admission.lastRefusal(), now).toMillis() <= c.rates().intervalMillis()) {
                cell.append(", it refused during the last ").append(age(Duration.ofMillis(c.rates().intervalMillis())));
            }
        }
        var rates = c.rates();
        if (rates.state() == StatusResponse.Rates.State.KNOWN) {
            cell.append("<br>in ").append(rate(rates.acceptedPerSecond())).append(" per s, delivered ").append(rate(rates.deliveredPerSecond())).append(" per s");
        } else {
            cell.append("<br>rates unknown");
        }
        return cell.toString();
    }

    private static String rate(double perSecond) {
        return String.format(Locale.ROOT, "%.1f", perSecond);
    }

    // ---- diagnostics

    private static void diagnostics(StringBuilder page, Model m, boolean refreshOff) {
        page.append("<p>Totals are cumulative and start again at zero when their owner restarts: the controller owns the queue and direct-attempt totals, each proxy its own hold and write counts. "
                + "Pending, in flight, spill and outbox figures are current gauges. Each section names its owner. The <a href=\"").append(href(View.OVERVIEW, refreshOff, null))
                .append("\">overview</a> adds the next step.</p>\n");
        stateAndAttention(page, m);
        page.append("<nav aria-label=\"Sections\"><a href=\"#clusters\">Clusters</a> <a href=\"#advice\">Advice</a> <a href=\"#preflight\">Preflight</a> "
                + "<a href=\"#controller\">Controller and proxies</a> <a href=\"#replication\">Replication</a> <a href=\"#queue\">Queue</a> "
                + "<a href=\"#spill\">Spill</a> <a href=\"#writes\">Writes</a></nav>\n");

        page.append("<section id=\"clusters\">\n<h2>Clusters</h2>\n<div class=\"scroll\"><table><caption>The clusters as the controller reaches them now</caption>"
                + "<tr><th>Cluster</th><th>URL</th><th>Ready</th><th>Capture state</th><th>Pending batches</th><th>Queue</th><th>Nodes</th><th>Verdict</th></tr>\n");
        for (Cluster c : m.clusters()) {
            page.append("<tr><td>").append(escape(c.name().name())).append("</td><td>").append(escape(c.url())).append("</td><td>").append(c.ready() ? "yes" : "no")
                    .append("</td><td>").append(escape(c.reported())).append("</td><td>").append(c.stats().pending())
                    .append("</td><td>").append(queueCell(c, m.now())).append("</td><td>").append(nodesCell(c.nodes())).append("</td><td>").append(c.verdict().html()).append("</td></tr>\n");
        }
        page.append("</table></div>\n</section>\n");

        page.append("<section id=\"advice\">\n<h2>Advice</h2>\n<ul>\n");
        for (Advice.Step step : m.advice()) {
            page.append("<li>").append(escape(Advice.sentence(step, c -> m.pending().get(c), m.now())));
            if (step.command() != null) {
                page.append("<pre>").append(escape(step.command())).append("</pre>");
            }
            page.append("</li>\n");
        }
        page.append("</ul>\n</section>\n");

        page.append("<section id=\"preflight\">\n<h2>Preflight check</h2>\n");
        preflight(page, m);
        page.append("</section>\n");

        page.append("<section id=\"controller\">\n<h2>Controller and proxies</h2>\n");
        controller(page, m.controller());
        page.append("</section>\n");

        var replication = new EnumMap<ClusterName, ReplicationSection.Cluster>(ClusterName.class);
        m.clusters().forEach(c -> replication.put(c.name(), c.replication()));
        page.append(ReplicationSection.html(m.route(), replication, m.now().toEpochMilli()));

        page.append("<section id=\"queue\">\n<h2>Queue</h2>\n<div class=\"scroll\"><table><caption>Batches that the controller delivers to each cluster, counted since the controller started</caption>"
                + "<tr><th>Cluster</th><th>Pending batches</th><th>Delivered</th><th>In flight</th><th>Failed</th><th>Rejected</th><th>Oldest pending batch, accepted</th></tr>\n");
        for (Cluster c : m.clusters()) {
            var s = c.stats();
            page.append("<tr><td>").append(escape(c.name().name())).append("</td><td>").append(s.pending()).append("</td><td>").append(s.delivered())
                    .append("</td><td>").append(s.inFlight()).append("</td><td>").append(s.failed()).append("</td><td>").append(s.rejected())
                    .append("</td><td>")
                    .append(s.oldestPendingAcceptedAt().map(at -> Math.max(0, Duration.between(at, m.now()).toSeconds()) + " s").orElse("none"))
                    .append("</td></tr>\n");
        }
        page.append("</table></div>\n<p>Pending, in flight and the oldest batch are current; the other counts are historical and say nothing of the present state of the cluster.</p>\n");
        page.append("<div class=\"scroll\"><table><caption>Requests held for each cluster, as the proxies last reported them</caption>"
                + "<tr><th>Cluster</th><th>Held requests</th><th>Hold timeouts</th></tr>\n");
        for (Cluster c : m.clusters()) {
            var holds = ControllerStatus.holds(m.controller(), c.name().name());
            page.append("<tr><td>").append(escape(c.name().name())).append("</td><td>").append(holds == null ? "unavailable" : Long.toString(holds.held()))
                    .append("</td><td>").append(holds == null ? "unavailable" : Long.toString(holds.holdTimeouts())).append("</td></tr>\n");
        }
        page.append("</table></div>\n<p>Each proxy counts since it started and the sum covers the proxies that reported, so a proxy that has not reported or is gone is missing from it; "
                + "unavailable means that none reported.</p>\n</section>\n");

        page.append("<section id=\"spill\">\n<h2>Spill</h2>\n");
        if (m.spillOffMemorySize() != null) {
            page.append("<p>The spill is off, as <code>switchyard.queue.spill-directory</code> is not set: the queue of each cluster stays in memory, up to "
                    + "<code>switchyard.queue.memory-size</code> of ").append(m.spillOffMemorySize())
                    .append(" bytes, and the outboxes of the clusters keep the changes beyond it.</p>\n");
        } else {
            spillTable(page, m);
        }
        page.append("</section>\n");

        page.append("<section id=\"writes\">\n<h2>Writes</h2>\n").append(writesNote(m.controller())).append("</section>\n");
    }

    private static void spillTable(StringBuilder page, Model m) {
        page.append("<div class=\"scroll\"><table><caption>The spill of each cluster's queue to disk, as it is now</caption>"
                + "<tr><th>Cluster</th><th>Spills</th><th>Spilled batches</th><th>Spilled bytes</th><th>Bytes on disk</th><th>Fault</th></tr>\n");
        for (Cluster c : m.clusters()) {
            var s = c.stats();
            page.append("<tr><td>").append(escape(c.name().name())).append("</td><td>").append(s.spilling() ? "yes" : "no")
                    .append("</td><td>").append(s.spilledBatches()).append("</td><td>").append(s.spilledBytes()).append("</td><td>").append(s.diskBytes())
                    .append("</td><td>")
                    .append(s.spillFault() == null ? "none" : escape(s.spillFault().cause()) + " since " + s.spillFault().since().truncatedTo(java.time.temporal.ChronoUnit.SECONDS))
                    .append("</td></tr>\n");
        }
        page.append("</table></div>\n");
        for (Cluster c : m.clusters()) {
            if (c.stats().spillFault() != null) {
                page.append("<p><strong class=\"Problem\">").append(escape(c.name().name())).append("</strong>: its spill cannot be read, so the controller delivers nothing to it: ")
                        .append(escape(SPILL_FAULT_REMEDY)).append("</p>\n");
            }
        }
    }

    private static void controller(StringBuilder page, ControllerStatus.View view) {
        if (view == null) {
            page.append("<p>No proxy has joined the controller yet, so it holds no freeze state and no acknowledgements.</p>\n");
            return;
        }
        Acks a = acks(view);
        page.append("<p>Writes freeze, as the controller sees it: ").append(freezeText(view.freeze())).append(".</p>\n");
        if (view.pendingCapture() != null) {
            var p = view.pendingCapture();
            page.append("<p>A capture change to ").append(escape(p.target().name())).append(" waits since ").append(p.requestedAt().truncatedTo(ChronoUnit.SECONDS))
                    .append(" for ").append(p.waitingFor().size()).append(p.target() == CaptureState.RECORDING ? " proxies to confirm the freeze." : " clusters.").append("</p>\n");
        }
        if (view.returnBarrier() != null) {
            page.append("<p>The return from a drain waits for ").append(view.returnBarrier().waitingFor().size()).append(" proxies to apply it.</p>\n");
        }
        page.append("<p>The release of the freeze is not confirmed by ").append(view.releasePending().size()).append(" proxies.</p>\n");
        page.append("<p>Active known proxies: ").append(a.active()).append("; ").append(view.disconnected()).append(" without contact; ")
                .append(a.acknowledged()).append(" acknowledged the desired state, ")
                .append(a.applying() == 0 ? "" : a.applying() + " are applying a change the controller published less than " + ControllerStatus.APPLYING.toSeconds() + " seconds ago, ")
                .append(a.behind()).append(" are behind it and ")
                .append(a.none()).append(" have not acknowledged anything since the controller started. Names and versions are in the authenticated status JSON.</p>\n");
        var delays = new EnumMap<ControllerStatus.Delay, Integer>(ControllerStatus.Delay.class);
        view.proxies().stream().filter(p -> p.state() == ControllerState.MemberState.ACTIVE)
                .forEach(p -> p.delays().forEach(d -> delays.merge(d, 1, Integer::sum)));
        if (!delays.isEmpty()) {
            page.append("<p>Proxies that hold something back: ");
            var parts = new ArrayList<String>();
            delays.forEach((d, n) -> parts.add(n + " " + d.name().toLowerCase(Locale.ROOT).replace('_', ' ')));
            page.append(escape(String.join(", ", parts))).append(".</p>\n");
        }
        var sampling = view.sampling();
        page.append("<p>Write counts: ").append(sampling.current()).append(" proxies report currently, ").append(sampling.stale())
                .append(" show the counts they last reported, ").append(sampling.unavailable()).append(" have not reported.</p>\n");
    }

    /** The preflight result as list items, never a node, realm, workflow or version (R-STA-11, R-STA-13). */
    private static List<String> preflightItems(Preflight.Result result) {
        var items = new ArrayList<String>();
        var workflows = new EnumMap<ClusterName, Set<String>>(ClusterName.class);
        var workflowCounts = new EnumMap<ClusterName, Integer>(ClusterName.class);
        var workflowChecks = new EnumMap<ClusterName, Preflight.Check>(ClusterName.class);
        for (Preflight.Check check : result.checks()) {
            if (check.status() == Preflight.Status.OK) {
                continue;
            }
            if (check.code() == StatusCode.WORKFLOW_ACROSS_SWITCH && check.cluster() != null) {
                workflows.computeIfAbsent(check.cluster(), c -> new HashSet<>()).add(String.valueOf(check.realm()));
                workflowCounts.merge(check.cluster(), 1, Integer::sum);
                workflowChecks.putIfAbsent(check.cluster(), check);
                continue;
            }
            items.add("<li><strong class=\"" + (check.status() == Preflight.Status.ERROR ? "Problem" : "Attention") + "\">" + check.status()
                    + "</strong> " + escape(check.code().name()) + (check.cluster() == null ? "" : " (" + escape(check.cluster().name()) + ")")
                    + ": " + escape(check.next()) + "</li>\n");
        }
        workflowChecks.forEach((cluster, check) -> {
            int count = workflowCounts.get(cluster);
            int realms = workflows.get(cluster).size();
            items.add("<li><strong class=\"Attention\">" + check.status() + "</strong> " + escape(check.code().name()) + " (" + escape(cluster.name()) + "): "
                    + count + (count == 1 ? " workflow in " : " workflows in ") + realms + (realms == 1 ? " realm" : " realms") + "; " + escape(check.next())
                    + ". The names are in the authenticated status JSON.</li>\n");
        });
        return items;
    }

    private static void preflight(StringBuilder page, Model m) {
        Preflight.Result result = m.preflight();
        if (result == null) {
            page.append("<p>No preflight check ran since the controller started. Run one:</p>\n<pre>").append(escape(Advice.PREFLIGHT_COMMAND)).append("</pre>\n");
            return;
        }
        var items = preflightItems(result);
        long problems = items.size();
        page.append("<p><strong>").append(problems == 0 ? "All checks passed" : problems + (problems == 1 ? " check needs" : " checks need") + " attention")
                .append("</strong>. Last checked ").append(result.at().truncatedTo(ChronoUnit.SECONDS)).append(" (").append(age(Duration.between(result.at(), m.now())))
                .append(" ago).</p>\n");
        if (problems > 0) {
            page.append("<ul>\n");
            items.forEach(page::append);
            page.append("</ul>\n");
        }
        page.append("<p>Run preflight again:</p>\n<pre>").append(escape(Advice.PREFLIGHT_COMMAND)).append("</pre>\n");
    }

    /** What the page says of the nodes of a cluster: counts only, never a node name (R-CAP-16). */
    private static String nodesCell(List<CacheClusterSummary> summaries) {
        if (summaries.isEmpty()) {
            return "none reported";
        }
        var parts = new ArrayList<String>();
        for (CacheClusterSummary s : summaries) {
            String label = summaries.size() > 1 && s.name() != null ? escape(s.name()) + ": " : "";
            if (!s.reporting()) {
                parts.add(label + "not reporting");
            } else {
                parts.add(label + s.recording() + " of " + s.members() + " record" + (s.split() ? ", split" : ""));
            }
        }
        return String.join("<br>", parts);
    }

    /**
     * What each proxy last reported of its holds and writes, as numbers only: never a key, a path, a realm or the identity of a proxy, which are numbered in the order of the status JSON;
     * a proxy without a report or without contact shows as such, so the totals are not read as complete and a missing report is not a zero (R-STA-19).
     */
    private static String writesNote(ControllerStatus.View view) {
        var unknown = ControllerStatus.unknownWrites(view);
        if (view == null || view.proxies().isEmpty()) {
            return "<p>Writes to the admin API and the realm endpoints: no proxy has reported its counts yet.</p>\n";
        }
        var sampling = view.sampling();
        var html = new StringBuilder("<p>Writes to the admin API and the realm endpoints, as each proxy last reported them, which can lag behind the proxy. Refused writes count since the proxy last applied recording; unknown writes and holds count since the proxy started: ")
                .append(sampling.current()).append(" proxies report currently, ").append(sampling.stale()).append(" have lost contact or left, ")
                .append(sampling.unavailable()).append(" have not reported")
                .append(unknown == null ? "" : "; " + unknown.values().stream().mapToLong(Long::longValue).sum() + " unknown writes in all")
                .append(". The paths, the keys and the rules are in the status JSON.</p>\n");
        html.append("<div class=\"scroll\"><table><caption>Counts of each proxy, numbered in the order of the status JSON; refused writes since recording was last applied, the others since the proxy started</caption><tr><th>Proxy</th><th>Counts</th><th>Age</th><th>Refused writes</th><th>Unknown writes</th>");
        for (ClusterName cluster : ClusterName.values()) {
            String name = escape(cluster.name());
            html.append("<th>Held for ").append(name).append("</th><th>Hold timeouts for ").append(name).append("</th><th>Hold overflows for ").append(name).append("</th>");
        }
        html.append("</tr>\n");
        int n = 0;
        for (ControllerStatus.Proxy proxy : view.proxies()) {
            var c = proxy.counters();
            boolean available = c.availability() != ControllerStatus.Availability.UNAVAILABLE;
            html.append("<tr><td>").append(++n).append("</td><td>").append(c.availability().name().toLowerCase(Locale.ROOT)).append("</td><td>")
                    .append(available ? c.ageMillis() / 1000 + " s" : "none").append("</td><td>")
                    .append(available ? Long.toString(c.refused().values().stream().mapToLong(Long::longValue).sum()) : "unavailable").append("</td><td>")
                    .append(available ? Long.toString(c.unknown().values().stream().mapToLong(Long::longValue).sum()) : "unavailable").append("</td>");
            for (ClusterName cluster : ClusterName.values()) {
                var held = available ? c.targets().get(cluster.name()) : null;
                html.append("<td>").append(held == null ? "unavailable" : Long.toString(held.held())).append("</td><td>")
                        .append(held == null ? "unavailable" : Long.toString(held.holdTimeouts())).append("</td><td>")
                        .append(held == null ? "unavailable" : Long.toString(held.holdOverflows())).append("</td>");
            }
            html.append("</tr>\n");
        }
        return html.append("</table></div>\n").toString();
    }
}
