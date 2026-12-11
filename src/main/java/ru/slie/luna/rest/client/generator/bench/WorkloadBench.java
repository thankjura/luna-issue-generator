package ru.slie.luna.rest.client.generator.bench;

import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.springframework.web.client.HttpStatusCodeException;
import ru.slie.luna.rest.client.LunaRestClient;
import ru.slie.luna.rest.client.generator.data.GeneratorConfig;
import ru.slie.luna.rest.client.generator.data.TextPool;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Simulates realistic concurrent Luna usage across up to 200 distinct authenticated users:
 * <ul>
 *     <li>45% opening issue pages (38% normal + 7% heavy outlier issues, full frontend cascade)</li>
 *     <li>30% navigator search (qs transform + search with custom columns + count)</li>
 *     <li>15% active writes (comments, workflow transitions, worklogs)</li>
 *     <li>10% reports (statistic group, two_dimensional, timesheet by user/period, worklog_week)</li>
 * </ul>
 * Integrates with {@code /rest/admin/perf_telemetry} when enabled on the server to capture per-endpoint SQL counts.
 */
public class WorkloadBench {
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final GeneratorConfig config;
    private final GeneratorConfig.Workload cfg;
    private final Workdir workdir;
    private final Path runDir;
    private final ServerMonitor monitor;
    private final PrintWriter out;
    private final LunaRestClient adminClient;
    private final TextPool text;

    private List<String> projectKeys = List.of();
    private List<String> navigatorFields = List.of("summary", "status", "priority", "assignee", "author", "created", "updated");
    private List<String> searchQueries = List.of();
    private List<String> stattableFields = List.of("status", "priority", "assignee", "issueType");
    private List<String> sampleIssueKeys = List.of();
    private List<String> activeIssueKeys = List.of();
    private List<String> heavyIssueKeys = List.of();

    public WorkloadBench(GeneratorConfig config, Workdir workdir, Path runDir, ServerMonitor monitor, PrintWriter out) {
        this.config = config;
        this.cfg = config.bench.workload;
        this.workdir = workdir;
        this.runDir = runDir;
        this.monitor = monitor;
        this.out = out;
        this.adminClient = new LunaRestClient(config.server.url, config.server.user, config.server.password, 8);
        this.text = new TextPool(config.seed ^ 0x55AA33CC11L);
    }

    public Map<String, Object> run() throws IOException {
        JsonNode summary = Workdir.JSON.readTree(workdir.summary().toFile());
        loadDatasetContext(summary);

        int maxVu = Math.max(cfg.saturationConcurrency,
                cfg.concurrency.stream().mapToInt(Integer::intValue).max().orElse(1));
        PoolingHttpClientConnectionManager sharedPool = LunaRestClient.createSharedPool(Math.max(maxVu * 4, 64));

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("startedAt", OffsetDateTime.now().toString());
        report.put("server", config.server.url);
        report.put("settings", cfg);

        try {
            List<LunaRestClient> userClients = authenticateUsers(summary, sharedPool, Math.max(maxVu, 50));
            report.put("authenticatedUsers", userClients.size());
            out.printf("Авторизовано сессий пользователей: %d (проектов: %d, activeIssues: %d, heavyIssues: %d, sampleIssues: %d)%n",
                       userClients.size(), projectKeys.size(), activeIssueKeys.size(), heavyIssueKeys.size(), sampleIssueKeys.size());
            out.flush();

            if (cfg.warmupSeconds > 0) {
                out.printf("%n== Прогрев (%d с, 10 VU) ==%n", cfg.warmupSeconds);
                out.flush();
                runPhase("warmup", 10, cfg.warmupSeconds, 50, 200, userClients, false);
            }

            List<Map<String, Object>> phases = new ArrayList<>();
            List<String> csvLines = new ArrayList<>();
            csvLines.add("phase,clients,operation,count,errors,rps,p50_ms,p95_ms,p99_ms,max_ms");

            // Phase 1: Single-user pure SQL/latency audit
            if (cfg.auditSeconds > 0) {
                phases.add(runMeasuredPhase("audit_1vu", 1, cfg.auditSeconds, 0, 0, userClients, csvLines));
            }

            // Phases 2..N: Realistic concurrent user levels with think time
            for (int clients : cfg.concurrency) {
                phases.add(runMeasuredPhase("users_" + clients, clients, cfg.durationSeconds,
                        cfg.minThinkMillis, cfg.maxThinkMillis, userClients, csvLines));
            }

            // Final phase: Peak saturation with 0 think time
            if (cfg.saturationConcurrency > 0 && cfg.saturationSeconds > 0) {
                phases.add(runMeasuredPhase("saturation_" + cfg.saturationConcurrency + "vu",
                        cfg.saturationConcurrency, cfg.saturationSeconds, 0, 0, userClients, csvLines));
            }

            Files.write(runDir.resolve("workload_latency.csv"), csvLines, StandardCharsets.UTF_8);
            report.put("phases", phases);
            report.put("finishedAt", OffsetDateTime.now().toString());
            return report;
        } finally {
            sharedPool.close();
        }
    }

    private void loadDatasetContext(JsonNode summary) throws IOException {
        List<String> projs = new ArrayList<>();
        for (JsonNode p : summary.path("projects")) {
            String key = p.path("key").asString("");
            if (!key.isEmpty()) {
                projs.add(key);
            }
        }
        this.projectKeys = projs;

        List<String> navFields = new ArrayList<>(List.of("summary", "status", "priority", "assignee", "author", "created", "updated"));
        List<String> statFields = new ArrayList<>(List.of("status", "priority", "assignee", "issueType"));
        int customAdded = 0;
        for (JsonNode f : summary.path("fields").path("list")) {
            String id = f.path("id").asString("");
            String type = f.path("type").asString("");
            if (!id.isEmpty() && customAdded < 6 && (type.equals("string") || type.equals("singleSelect") || type.equals("integer") || type.equals("date") || type.equals("user") || type.equals("label"))) {
                navFields.add(id);
                customAdded++;
            }
            if (!id.isEmpty() && type.equals("singleSelect") && statFields.size() < 6) {
                statFields.add(id);
            }
        }
        this.navigatorFields = navFields;
        this.stattableFields = statFields;

        // Build diverse QS query pool
        List<String> queries = new ArrayList<>();
        queries.add("assignee = currentUser() order by updated desc");
        queries.add("created >= 2020-01-01 order by updated desc");
        queries.add("(summary ~ \"dolor\" or description ~ \"lorem\") order by created desc");
        queries.add("summary ~ \"amet\" order by updated desc");
        for (String pk : projectKeys) {
            queries.add("project = " + pk + " and statusCategory != done order by priority desc");
            queries.add("project = " + pk + " order by key desc");
        }
        int controlAdded = 0;
        for (JsonNode c : summary.path("controls")) {
            String q = c.path("query").asString("");
            if (!q.isEmpty() && controlAdded < 12) {
                queries.add(q);
                controlAdded++;
            }
        }
        this.searchQueries = queries;

        // Load issue keys from data/issue-keys.json
        Path keysFile = workdir.data().resolve("issue-keys.json");
        if (Files.isRegularFile(keysFile)) {
            JsonNode keysJson = Workdir.JSON.readTree(keysFile.toFile());
            this.sampleIssueKeys = readStringList(keysJson.path("sampleIssueKeys"));
            this.activeIssueKeys = readStringList(keysJson.path("activeIssueKeys"));
            this.heavyIssueKeys = readStringList(keysJson.path("heavyIssueKeys"));
        }
        if (this.sampleIssueKeys.isEmpty()) {
            this.sampleIssueKeys = fetchFallbackKeys();
        }
        if (this.activeIssueKeys.isEmpty()) {
            this.activeIssueKeys = this.sampleIssueKeys;
        }
        if (this.heavyIssueKeys.isEmpty()) {
            this.heavyIssueKeys = this.activeIssueKeys.subList(0, Math.min(20, this.activeIssueKeys.size()));
        }
    }

    private List<String> fetchFallbackKeys() {
        List<String> outKeys = new ArrayList<>();
        for (String pk : projectKeys) {
            try {
                JsonNode res = adminClient.postJson("/rest/issues/search", Map.of(
                        "qs", "project = " + pk + " order by key asc",
                        "fields", List.of("summary"),
                        "limit", 100,
                        "page", 1
                ));
                for (JsonNode r : res.path("results")) {
                    String k = r.path("key").asString("");
                    if (!k.isEmpty()) {
                        outKeys.add(k);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return outKeys;
    }

    private static List<String> readStringList(JsonNode node) {
        List<String> list = new ArrayList<>();
        if (node != null && node.isArray()) {
            for (JsonNode n : node) {
                String s = n.asString("");
                if (!s.isEmpty()) {
                    list.add(s);
                }
            }
        }
        return list;
    }

    private List<LunaRestClient> authenticateUsers(JsonNode summary, PoolingHttpClientConnectionManager sharedPool, int desired) {
        List<JsonNode> accounts = new ArrayList<>();
        for (JsonNode u : summary.path("users").path("accounts")) {
            accounts.add(u);
        }
        if (accounts.isEmpty()) {
            return List.of(LunaRestClient.forSessionUser(config.server.url, config.server.user, config.server.password, sharedPool));
        }
        int target = Math.min(accounts.size(), Math.max(desired, accounts.size()));
        List<LunaRestClient> clients = Collections.synchronizedList(new ArrayList<>(target));
        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            for (int i = 0; i < target; i++) {
                JsonNode acc = accounts.get(i);
                String login = acc.path("login").asString("");
                String password = acc.path("password").asString("");
                if (login.isEmpty() || password.isEmpty()) {
                    continue;
                }
                futures.add(CompletableFuture.runAsync(() -> {
                    try {
                        clients.add(LunaRestClient.forSessionUser(config.server.url, login, password, sharedPool));
                    } catch (Exception ignored) {
                    }
                }, exec));
            }
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
        }
        return clients.isEmpty() ? List.of(adminClient) : new ArrayList<>(clients);
    }

    private Map<String, Object> runMeasuredPhase(String name, int clients, int durationSec,
                                                 int minThinkMs, int maxThinkMs,
                                                 List<LunaRestClient> userClients,
                                                 List<String> csvLines) throws IOException {
        out.printf("%n>>> PHASE: %s (%d VU, %ds, think=%d..%dms)%n", name, clients, durationSec, minThinkMs, maxThinkMs);
        out.flush();
        resetServerTelemetry();
        double from = monitor.elapsed();
        PhaseResult result = runPhase(name, clients, durationSec, minThinkMs, maxThinkMs, userClients, true);
        double to = monitor.elapsed();
        JsonNode serverTelemetry = fetchServerTelemetry();
        Map<String, Object> load = monitor.stats(from, to);

        Map<String, Object> phaseMap = new LinkedHashMap<>();
        phaseMap.put("name", name);
        phaseMap.put("clients", clients);
        phaseMap.put("durationSeconds", ServerMonitor.round(result.elapsedSeconds));
        phaseMap.put("minThinkMillis", minThinkMs);
        phaseMap.put("maxThinkMillis", maxThinkMs);
        phaseMap.put("totalHttpRequests", result.totalHttpRequests);
        phaseMap.put("totalErrors", result.totalErrors);
        phaseMap.put("httpRps", ServerMonitor.round(result.totalHttpRequests / Math.max(result.elapsedSeconds, 0.001)));
        phaseMap.put("operations", result.operations);
        phaseMap.put("errorSamples", result.errorSamples);
        phaseMap.put("load", load);
        if (serverTelemetry != null) {
            phaseMap.put("serverTelemetry", Workdir.JSON.convertValue(serverTelemetry, Map.class));
            writeSqlCsv(name, serverTelemetry);
        }

        out.printf(Locale.ROOT, "  HTTP reqs=%d, errors=%d, RPS=%.1f%n",
                   result.totalHttpRequests, result.totalErrors, result.totalHttpRequests / Math.max(result.elapsedSeconds, 0.001));
        out.printf("  %-34s %7s %6s %7s %8s %8s %8s %8s%n", "operation", "count", "err", "rps", "p50ms", "p95ms", "p99ms", "maxms");
        for (Map<String, Object> op : result.operations) {
            out.printf(Locale.ROOT, "  %-34s %7s %6s %7s %8s %8s %8s %8s%n",
                       op.get("operation"), op.get("count"), op.get("errors"), op.get("rps"),
                       op.get("p50Ms"), op.get("p95Ms"), op.get("p99Ms"), op.get("maxMs"));
            csvLines.add(String.join(",",
                    name, String.valueOf(clients), String.valueOf(op.get("operation")),
                    String.valueOf(op.get("count")), String.valueOf(op.get("errors")),
                    String.valueOf(op.get("rps")), String.valueOf(op.get("p50Ms")),
                    String.valueOf(op.get("p95Ms")), String.valueOf(op.get("p99Ms")),
                    String.valueOf(op.get("maxMs"))));
        }
        out.flush();
        return phaseMap;
    }

    private PhaseResult runPhase(String name, int clients, int durationSec,
                                 int minThinkMs, int maxThinkMs,
                                 List<LunaRestClient> userClients, boolean recordMetrics) {
        Map<String, OpMetrics> ops = new ConcurrentHashMap<>();
        AtomicLong totalHttp = new AtomicLong();
        AtomicLong totalErr = new AtomicLong();
        ConcurrentLinkedQueue<String> errorSamples = new ConcurrentLinkedQueue<>();

        long startNanos = System.nanoTime();
        long deadline = startNanos + durationSec * 1_000_000_000L;

        try (ExecutorService workerExec = Executors.newVirtualThreadPerTaskExecutor();
             ExecutorService subExec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<Void>> workers = new ArrayList<>(clients);
            for (int i = 0; i < clients; i++) {
                final LunaRestClient userClient = userClients.get(i % userClients.size());
                workers.add(CompletableFuture.runAsync(() -> {
                    ThreadLocalRandom rnd = ThreadLocalRandom.current();
                    while (System.nanoTime() < deadline) {
                        int roll = rnd.nextInt(100);
                        if (roll < 38) {
                            runIssueViewCascade(userClient, false, subExec, ops, totalHttp, totalErr, errorSamples, recordMetrics);
                        } else if (roll < 45) {
                            runIssueViewCascade(userClient, true, subExec, ops, totalHttp, totalErr, errorSamples, recordMetrics);
                        } else if (roll < 75) {
                            runNavigatorSearch(userClient, ops, totalHttp, totalErr, errorSamples, recordMetrics);
                        } else if (roll < 90) {
                            runWriteActivity(userClient, ops, totalHttp, totalErr, errorSamples, recordMetrics);
                        } else {
                            runReport(userClient, ops, totalHttp, totalErr, errorSamples, recordMetrics);
                        }

                        if (maxThinkMs > 0 && System.nanoTime() < deadline) {
                            int sleepMs = minThinkMs >= maxThinkMs ? minThinkMs : rnd.nextInt(minThinkMs, maxThinkMs + 1);
                            long remainMs = (deadline - System.nanoTime()) / 1_000_000L;
                            if (remainMs > 0) {
                                try {
                                    Thread.sleep(Math.min(sleepMs, remainMs));
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    return;
                                }
                            }
                        }
                    }
                }, workerExec));
            }
            CompletableFuture.allOf(workers.toArray(CompletableFuture[]::new)).join();
        }

        double elapsedSec = (System.nanoTime() - startNanos) / 1e9;
        List<Map<String, Object>> opList = new ArrayList<>();
        List<String> sortedKeys = new ArrayList<>(ops.keySet());
        Collections.sort(sortedKeys);
        for (String opName : sortedKeys) {
            opList.add(ops.get(opName).summarize(opName, elapsedSec));
        }
        return new PhaseResult(elapsedSec, totalHttp.get(), totalErr.get(), opList, new ArrayList<>(errorSamples));
    }

    // ------------------------------------------------------------------ scenarios

    private void runIssueViewCascade(LunaRestClient client, boolean heavy, ExecutorService subExec,
                                     Map<String, OpMetrics> ops, AtomicLong totalHttp, AtomicLong totalErr,
                                     ConcurrentLinkedQueue<String> errorSamples, boolean record) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        String key;
        if (heavy) {
            key = heavyIssueKeys.get(rnd.nextInt(heavyIssueKeys.size()));
        } else {
            key = rnd.nextInt(100) < 75
                    ? activeIssueKeys.get(rnd.nextInt(activeIssueKeys.size()))
                    : sampleIssueKeys.get(rnd.nextInt(sampleIssueKeys.size()));
        }
        String scenarioOp = heavy ? "scenario:open_issue_heavy" : "scenario:open_issue_normal";
        String viewOp = heavy ? "issue_view_heavy" : "issue_view_normal";
        long scenStart = System.nanoTime();
        boolean ok = timedHttp(viewOp, ops, totalHttp, totalErr, errorSamples, record,
                () -> client.getJson("/rest/issue_meta/view/{key}", key));
        if (ok) {
            boolean fetchChanges = rnd.nextInt(100) < 30;
            CompletableFuture<Void> fComments = CompletableFuture.runAsync(() ->
                    timedHttp(heavy ? "issue_comments_heavy" : "issue_comments", ops, totalHttp, totalErr, errorSamples, record,
                            () -> client.getJson("/rest/issues/{key}/comments/roots?page=1&limit=20", key)), subExec);
            CompletableFuture<Void> fLinks = CompletableFuture.runAsync(() ->
                    timedHttp("issue_links", ops, totalHttp, totalErr, errorSamples, record,
                            () -> client.getJson("/rest/issues/{key}/links", key)), subExec);
            CompletableFuture<Void> fSubtasks = CompletableFuture.runAsync(() ->
                    timedHttp("issue_subtasks", ops, totalHttp, totalErr, errorSamples, record,
                            () -> client.getJson("/rest/issues/{key}/subtasks", key)), subExec);
            if (fetchChanges) {
                CompletableFuture<Void> fChanges = CompletableFuture.runAsync(() ->
                        timedHttp("issue_changes", ops, totalHttp, totalErr, errorSamples, record,
                                () -> client.getJson("/rest/issues/{key}/changes?page=1&limit=20", key)), subExec);
                CompletableFuture.allOf(fComments, fLinks, fSubtasks, fChanges).join();
            } else {
                CompletableFuture.allOf(fComments, fLinks, fSubtasks).join();
            }
        }
        if (record) {
            ops.computeIfAbsent(scenarioOp, k -> new OpMetrics()).record((System.nanoTime() - scenStart) / 1e6, !ok);
        }
    }

    private void runNavigatorSearch(LunaRestClient client, Map<String, OpMetrics> ops,
                                    AtomicLong totalHttp, AtomicLong totalErr,
                                    ConcurrentLinkedQueue<String> errorSamples, boolean record) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        String qs = searchQueries.get(rnd.nextInt(searchQueries.size()));
        long scenStart = System.nanoTime();
        timedHttp("qs_transform", ops, totalHttp, totalErr, errorSamples, record,
                () -> client.postJson("/rest/qs/transform", Map.of("qs", qs)));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("qs", qs);
        body.put("fields", navigatorFields);
        body.put("limit", 50);
        body.put("page", rnd.nextInt(100) < 75 ? 1 : rnd.nextInt(2, 6));
        body.put("perms", true);
        body.put("updateActivity", rnd.nextBoolean());
        boolean ok = timedHttp("issues_search", ops, totalHttp, totalErr, errorSamples, record,
                () -> client.postJson("/rest/issues/search", body));

        if (rnd.nextInt(100) < 30) {
            timedHttp("issues_count", ops, totalHttp, totalErr, errorSamples, record,
                    () -> client.postJson("/rest/issues/count", Map.of("qs", qs)));
        }
        if (record) {
            ops.computeIfAbsent("scenario:navigator_search", k -> new OpMetrics()).record((System.nanoTime() - scenStart) / 1e6, !ok);
        }
    }

    private void runWriteActivity(LunaRestClient client, Map<String, OpMetrics> ops,
                                  AtomicLong totalHttp, AtomicLong totalErr,
                                  ConcurrentLinkedQueue<String> errorSamples, boolean record) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        String key = activeIssueKeys.get(rnd.nextInt(activeIssueKeys.size()));
        int roll = rnd.nextInt(100);
        if (roll < 50) {
            timedHttp("write_comment", ops, totalHttp, totalErr, errorSamples, record,
                    () -> client.postJson("/rest/issues/{key}/comments", Map.of("text", text.paragraphs(1)), key));
        } else if (roll < 80) {
            long start = System.nanoTime();
            JsonNode[] actionsHolder = new JsonNode[1];
            boolean ok = timedHttp("transit_get_actions", ops, totalHttp, totalErr, errorSamples, record, () -> {
                actionsHolder[0] = client.getJson("/rest/issue_meta/view/{key}/actions", key);
            });
            if (ok && actionsHolder[0] != null && actionsHolder[0].isArray() && !actionsHolder[0].isEmpty()) {
                List<Integer> simpleIds = new ArrayList<>();
                for (JsonNode a : actionsHolder[0]) {
                    if (a.path("screenId").isNull() || a.path("screenId").asLong(0) == 0) {
                        simpleIds.add(a.path("actionId").asInt());
                    }
                }
                int actionId = !simpleIds.isEmpty()
                        ? simpleIds.get(rnd.nextInt(simpleIds.size()))
                        : actionsHolder[0].get(0).path("actionId").asInt();
                timedHttp("transit_get_form", ops, totalHttp, totalErr, errorSamples, record,
                        () -> client.getJson("/rest/issue_meta/transit/{key}/{actionId}", key, actionId));
                ok = timedHttp("write_transition", ops, totalHttp, totalErr, errorSamples, record,
                        () -> client.postJson("/rest/issues/{key}/transitions/{actionId}", Map.of(), key, actionId));
            }
            if (record) {
                ops.computeIfAbsent("scenario:status_transition", k -> new OpMetrics()).record((System.nanoTime() - start) / 1e6, !ok);
            }
        } else {
            String startDate = LocalDate.now().minusDays(rnd.nextInt(0, 14)).format(DATE_FMT) + " 10:00";
            timedHttp("write_worklog", ops, totalHttp, totalErr, errorSamples, record,
                    () -> client.postJson("/rest/issues/{key}/worklogs",
                            Map.of("startDate", startDate, "timeSpent", "1h 30m", "comment", text.sentence()), key));
        }
    }

    private void runReport(LunaRestClient client, Map<String, OpMetrics> ops,
                           AtomicLong totalHttp, AtomicLong totalErr,
                           ConcurrentLinkedQueue<String> errorSamples, boolean record) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        String proj = projectKeys.isEmpty() ? "PERF1" : projectKeys.get(rnd.nextInt(projectKeys.size()));
        int roll = rnd.nextInt(100);
        if (roll < 30) {
            String field = stattableFields.get(rnd.nextInt(stattableFields.size()));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("fieldId", field);
            if (rnd.nextBoolean()) {
                body.put("projectOrFilterId", proj);
            } else {
                body.put("qs", "");
            }
            timedHttp("report_statistic_group", ops, totalHttp, totalErr, errorSamples, record,
                    () -> client.postJson("/rest/report/statistic/group", body));
        } else if (roll < 55) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("xFieldId", "status");
            body.put("yFieldId", rnd.nextBoolean() ? "priority" : "assignee");
            if (rnd.nextBoolean()) {
                body.put("projectOrFilterId", proj);
            } else {
                body.put("qs", "");
            }
            timedHttp("report_statistic_2d", ops, totalHttp, totalErr, errorSamples, record,
                    () -> client.postJson("/rest/report/statistic/two_dimensional", body));
        } else if (roll < 80) {
            LocalDate today = LocalDate.now();
            String start = today.minusDays(30).format(DATE_FMT);
            String finish = today.format(DATE_FMT);
            if (rnd.nextBoolean()) {
                timedHttp("report_timesheet_by_user", ops, totalHttp, totalErr, errorSamples, record,
                        () -> client.getJson("/rest/reports/timesheet/issues_by_user?projectOrFilter={p}&startDate={s}&finishDate={f}", proj, start, finish));
            } else {
                timedHttp("report_timesheet_by_period", ops, totalHttp, totalErr, errorSamples, record,
                        () -> client.getJson("/rest/reports/timesheet/issues_by_period?projectOrFilter={p}&startDate={s}&finishDate={f}", proj, start, finish));
            }
        } else {
            LocalDate monday = LocalDate.now().minusWeeks(rnd.nextInt(0, 4)).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            String dateStr = monday.format(DATE_FMT);
            timedHttp("report_worklog_week", ops, totalHttp, totalErr, errorSamples, record,
                    () -> client.getJson("/rest/reports/worklog_week?date={d}", dateStr));
        }
    }

    private boolean timedHttp(String opName, Map<String, OpMetrics> ops, AtomicLong totalHttp, AtomicLong totalErr,
                              ConcurrentLinkedQueue<String> errorSamples, boolean record, Runnable call) {
        long t0 = System.nanoTime();
        try {
            call.run();
            if (record) {
                totalHttp.incrementAndGet();
                ops.computeIfAbsent(opName, k -> new OpMetrics()).record((System.nanoTime() - t0) / 1e6, false);
            }
            return true;
        } catch (Exception e) {
            if (record) {
                totalHttp.incrementAndGet();
                totalErr.incrementAndGet();
                ops.computeIfAbsent(opName, k -> new OpMetrics()).record((System.nanoTime() - t0) / 1e6, true);
                if (errorSamples.size() < 25) {
                    String msg = e instanceof HttpStatusCodeException he
                            ? opName + ": HTTP " + he.getStatusCode().value() + " " + truncate(he.getResponseBodyAsString())
                            : opName + ": " + e.getClass().getSimpleName() + ": " + truncate(e.getMessage());
                    errorSamples.add(msg);
                }
            }
            return false;
        }
    }

    private void resetServerTelemetry() {
        try {
            adminClient.postJson("/rest/admin/perf_telemetry/reset", Map.of());
        } catch (Exception ignored) {
        }
    }

    private JsonNode fetchServerTelemetry() {
        try {
            return adminClient.getJson("/rest/admin/perf_telemetry");
        } catch (Exception ignored) {
            return null;
        }
    }

    private void writeSqlCsv(String phaseName, JsonNode telemetry) throws IOException {
        List<String> lines = new ArrayList<>();
        lines.add("endpoint,requests,errors,avg_ms,p50_ms,p95_ms,p99_ms,max_ms,avg_sql,p95_sql,max_sql,total_sql,avg_db_ms,avg_conn_wait_ms,l2_hits,l2_misses");
        for (JsonNode ep : telemetry.path("endpoints")) {
            lines.add(String.join(",",
                    SearchBench.csv(ep.path("endpoint").asString("")),
                    ep.path("requests").asString("0"),
                    ep.path("errors").asString("0"),
                    ep.path("avgMs").asString("0"),
                    ep.path("p50Ms").asString("0"),
                    ep.path("p95Ms").asString("0"),
                    ep.path("p99Ms").asString("0"),
                    ep.path("maxMs").asString("0"),
                    ep.path("avgSql").asString("0"),
                    ep.path("p95Sql").asString("0"),
                    ep.path("maxSql").asString("0"),
                    ep.path("totalSql").asString("0"),
                    ep.path("avgDbMs").asString("0"),
                    ep.path("avgConnWaitMs").asString("0"),
                    ep.path("l2Hits").asString("0"),
                    ep.path("l2Misses").asString("0")));
        }
        Files.write(runDir.resolve("phases_" + phaseName + "_sql.csv"), lines, StandardCharsets.UTF_8);
    }

    private static String truncate(String s) {
        if (s == null) return "";
        s = s.replaceAll("\\s+", " ");
        return s.length() > 160 ? s.substring(0, 160) + "..." : s;
    }

    private record PhaseResult(double elapsedSeconds, long totalHttpRequests, long totalErrors,
                               List<Map<String, Object>> operations, List<String> errorSamples) {}

    private static final class OpMetrics {
        final ConcurrentLinkedQueue<Double> latencies = new ConcurrentLinkedQueue<>();
        final AtomicLong errors = new AtomicLong();

        void record(double ms, boolean error) {
            latencies.add(ms);
            if (error) {
                errors.incrementAndGet();
            }
        }

        Map<String, Object> summarize(String opName, double elapsedSeconds) {
            double[] arr = latencies.stream().mapToDouble(Double::doubleValue).sorted().toArray();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("operation", opName);
            m.put("count", arr.length);
            m.put("errors", errors.get());
            m.put("rps", ServerMonitor.round(arr.length / Math.max(elapsedSeconds, 0.001)));
            m.put("p50Ms", arr.length > 0 ? ServerMonitor.round(pct(arr, 50)) : 0.0);
            m.put("p95Ms", arr.length > 0 ? ServerMonitor.round(pct(arr, 95)) : 0.0);
            m.put("p99Ms", arr.length > 0 ? ServerMonitor.round(pct(arr, 99)) : 0.0);
            m.put("maxMs", arr.length > 0 ? ServerMonitor.round(arr[arr.length - 1]) : 0.0);
            return m;
        }

        private static double pct(double[] sorted, double p) {
            int idx = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
            return sorted[Math.max(0, Math.min(sorted.length - 1, idx))];
        }
    }
}
