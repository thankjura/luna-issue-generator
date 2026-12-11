package ru.slie.luna.rest.client.generator.commands;

import org.springframework.web.client.HttpStatusCodeException;
import picocli.CommandLine;
import ru.slie.luna.rest.client.LunaRestClient;
import ru.slie.luna.rest.client.generator.MainCommand;
import ru.slie.luna.rest.client.generator.ProgressBar;
import ru.slie.luna.rest.client.generator.data.TextPool;
import ru.slie.luna.rest.client.model.RemoteIssue;
import ru.slie.luna.rest.client.model.RemoteIssueType;
import ru.slie.luna.rest.client.model.RemotePriority;
import ru.slie.luna.rest.client.model.RemoteProjectWithSchemas;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;

@CommandLine.Command(name = "structure",
        description = "Управление тестовыми проектами Project Structure",
        subcommands = {StructureCommand.Gen.class})
public class StructureCommand implements Runnable {
    @CommandLine.ParentCommand
    private MainCommand mainCommand;

    @Override
    public void run() {
        CommandLine.usage(this, System.out);
    }

    @CommandLine.Command(name = "gen", mixinStandardHelpOptions = true,
            description = {
                    "Создать проект из шаблона Project Structure и наполнить его иерархией задач.",
                    "Без --apply только показывает план. Состояние сохраняется после каждой задачи."
            })
    static class Gen implements Callable<Integer> {
        private static final String DEFAULT_MODE = "ALL_AUTO";
        private static final String PLUGIN_REST = "/rest/plugin/ru.slie.luna.plugins.project-structure";

        @CommandLine.ParentCommand
        private StructureCommand parent;

        @CommandLine.Spec
        private CommandLine.Model.CommandSpec spec;

        @CommandLine.Option(names = {"-k", "--project"}, description = "Ключ нового проекта", defaultValue = "PERF1000")
        private String projectKey;

        @CommandLine.Option(names = "--name", description = "Название проекта")
        private String projectName;

        @CommandLine.Option(names = {"-c", "--count"}, description = "Общее число задач, включая этапы", defaultValue = "1000")
        private int count;

        @CommandLine.Option(names = "--roots", description = "Число корневых этапов", defaultValue = "20")
        private int roots;

        @CommandLine.Option(names = "--template-id", description = "ID шаблона; по умолчанию первый доступный")
        private Long templateId;

        @CommandLine.Option(names = "--region-id", description = "ID региона; по умолчанию первый доступный")
        private Long regionId;

        @CommandLine.Option(names = "--portfolio-id", description = "ID портфеля; по умолчанию первый доступный")
        private Long portfolioId;

        @CommandLine.Option(names = "--customer-id", description = "ID заказчика; по умолчанию первый доступный")
        private Long customerId;

        @CommandLine.Option(names = "--start", description = "Начало проекта (YYYY-MM-DD); по умолчанию сегодня")
        private LocalDate projectStart;

        @CommandLine.Option(names = "--end", description = "Планируемое окончание проекта (YYYY-MM-DD)")
        private LocalDate projectEnd;

        @CommandLine.Option(names = "--seed", description = "Seed текстов задач", defaultValue = "42")
        private long seed;

        @CommandLine.Option(names = {"-o", "--out"}, description = "Каталог состояния и сводок", defaultValue = "structure-generator-data")
        private Path outDir;

        @CommandLine.Option(names = "--apply", description = "Выполнить изменения; без флага работает dry-run")
        private boolean apply;

        private final JsonMapper json = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();
        private LunaRestClient client;
        private State state;
        private Path statePath;
        private PrintWriter out;
        private PrintWriter err;

        @Override
        public Integer call() {
            out = spec.commandLine().getOut();
            err = spec.commandLine().getErr();
            projectKey = projectKey.trim().toUpperCase(Locale.ROOT);
            validateOptions();

            int leaves = count - roots;
            int links = Math.max(0, leaves - Math.min(roots, leaves));
            out.printf("Проект: %s (%s)%n", projectKey,
                    projectName == null ? "Structure load test " + projectKey : projectName);
            out.printf("План: %d задач = %d этапов + %d листовых задач; связей предшественников: %d%n",
                    count, roots, leaves, links);
            out.printf("Режим планирования: %s; длительность листовых задач: 1–10 рабочих дней%n", DEFAULT_MODE);
            if (!apply) {
                out.println("Dry-run: изменений не будет. Для создания добавьте --apply.");
                out.flush();
                return 0;
            }

            client = parent.mainCommand.getLunaClient();
            statePath = outDir.toAbsolutePath().resolve(projectKey).resolve("state.json");
            try {
                Files.createDirectories(statePath.getParent());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            try {
                loadOrCreateState();
                createProjectIfNeeded();
                StructureFields fields = configureStructure();
                IssueTypes issueTypes = resolveIssueTypes();
                List<Long> priorities = resolvePriorities();
                generateIssues(fields, issueTypes, priorities);
                return finish();
            } catch (HttpStatusCodeException e) {
                err.printf("Ошибка сервера: %s %s%n", e.getStatusCode(), e.getResponseBodyAsString());
                err.printf("Исправьте ошибку и повторите команду: состояние сохранено в %s%n", statePath);
                return 1;
            } catch (IllegalStateException | IllegalArgumentException | UncheckedIOException e) {
                err.println(e.getMessage());
                return 1;
            } finally {
                out.flush();
                err.flush();
            }
        }

        private void validateOptions() {
            if (!projectKey.matches("[A-Z][A-Z0-9]*")) {
                throw parameterException("Ключ проекта должен содержать только латинские буквы и цифры и начинаться с буквы");
            }
            if (count < 1) {
                throw parameterException("--count должен быть больше нуля");
            }
            if (roots < 1 || roots > count) {
                throw parameterException("--roots должен быть от 1 до --count");
            }
            if (projectStart != null && projectEnd != null && projectEnd.isBefore(projectStart)) {
                throw parameterException("--end не может быть раньше --start");
            }
            if (templateId != null && templateId <= 0) {
                throw parameterException("--template-id должен быть больше нуля");
            }
            if (regionId != null && regionId <= 0 || portfolioId != null && portfolioId <= 0
                    || customerId != null && customerId <= 0) {
                throw parameterException("ID региона, портфеля и заказчика должны быть больше нуля");
            }
        }

        private CommandLine.ParameterException parameterException(String message) {
            return new CommandLine.ParameterException(spec.commandLine(), message);
        }

        private void loadOrCreateState() {
            if (Files.exists(statePath)) {
                state = json.readValue(statePath.toFile(), State.class);
                if (!Objects.equals(state.server, parent.mainCommand.getBaseUrl())
                        || !Objects.equals(state.projectKey, projectKey)) {
                    throw new IllegalStateException("Файл состояния относится к другому серверу или проекту: " + statePath);
                }
                if (state.count != count || state.roots != roots || state.seed != seed) {
                    throw new IllegalStateException("Параметры --count, --roots и --seed должны совпадать с сохранённым состоянием " + statePath);
                }
                if (projectStart != null && !projectStart.toString().equals(state.projectStart)) {
                    throw new IllegalStateException("Дата --start отличается от сохранённой: " + state.projectStart);
                }
                if (projectEnd != null && !projectEnd.toString().equals(state.projectEnd)) {
                    throw new IllegalStateException("Дата --end отличается от сохранённой: " + state.projectEnd);
                }
                if (templateId != null && templateId != state.templateId) {
                    throw new IllegalStateException("ID --template-id отличается от сохранённого: " + state.templateId);
                }
                if (regionId != null && !regionId.equals(state.regionId)
                        || portfolioId != null && !portfolioId.equals(state.portfolioId)
                        || customerId != null && !customerId.equals(state.customerId)) {
                    throw new IllegalStateException("ID региона, портфеля и заказчика должны совпадать с сохранённым состоянием");
                }
                out.printf("Продолжаю генерацию: уже создано %d/%d задач%n", state.issueKeys.size(), count);
                return;
            }

            long selectedTemplate = templateId == null ? findFirstTemplate() : templateId;
            long selectedRegion = regionId == null ? findFirstDictionaryEntry("REGION") : regionId;
            long selectedPortfolio = portfolioId == null ? findFirstDictionaryEntry("PORTFOLIO") : portfolioId;
            long selectedCustomer = customerId == null ? findFirstDictionaryEntry("CUSTOMER") : customerId;
            state = new State();
            state.server = parent.mainCommand.getBaseUrl();
            state.projectKey = projectKey;
            state.projectName = projectName == null ? "Structure load test " + projectKey : projectName;
            state.templateId = selectedTemplate;
            state.regionId = selectedRegion;
            state.portfolioId = selectedPortfolio;
            state.customerId = selectedCustomer;
            state.projectStart = (projectStart == null ? LocalDate.now() : projectStart).toString();
            state.projectEnd = projectEnd == null ? null : projectEnd.toString();
            state.count = count;
            state.roots = roots;
            state.seed = seed;
            state.createdAt = Instant.now().toString();
        }

        private long findFirstTemplate() {
            JsonNode page = client.getJson(PLUGIN_REST + "/prom/templates?page={page}", 1);
            JsonNode results = page.path("results");
            if (!results.isArray() || results.isEmpty()) {
                throw new IllegalStateException("В Project Structure нет доступных шаблонов проектов");
            }
            long id = results.get(0).path("id").asLong();
            out.printf("Шаблон: %s (ID %d)%n", results.get(0).path("name").asString(), id);
            return id;
        }

        private long findFirstDictionaryEntry(String type) {
            JsonNode page = client.getJson(PLUGIN_REST + "/prom/dictionaries/{type}?page={page}", type, 1);
            JsonNode results = page.path("results");
            if (!results.isArray() || results.isEmpty()) {
                throw new IllegalStateException("В Project Structure пустой обязательный справочник " + type);
            }
            long id = results.get(0).path("id").asLong();
            out.printf("Справочник %s: %s (ID %d)%n", type, results.get(0).path("name").asString(), id);
            return id;
        }

        private void createProjectIfNeeded() {
            if (state.projectCreated) {
                return;
            }
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("templateId", state.templateId);
            request.put("regionId", state.regionId);
            request.put("portfolioId", state.portfolioId);
            request.put("customerId", state.customerId);
            request.put("name", state.projectName);
            request.put("key", state.projectKey);
            request.put("description", "Нагрузочный тест фронтенда Project Structure: " + state.count + " задач");
            request.put("projectStart", state.projectStart);
            request.put("projectEnd", state.projectEnd);
            JsonNode created = client.postJson(PLUGIN_REST + "/prom/projects/create", request);
            if (!projectKey.equals(created.path("key").asString())) {
                throw new IllegalStateException("Сервер вернул неожиданный ответ при создании проекта: " + created);
            }
            state.projectCreated = true;
            saveState();
            out.printf("Создан проект %s из шаблона ID %d%n", projectKey, state.templateId);
        }

        private StructureFields configureStructure() {
            JsonNode page = client.getJson(PLUGIN_REST + "/project/{key}/structure/settings", projectKey);
            JsonNode settings = page.path("settings");
            String parentField = settings.path("parentFieldId").asString(null);
            String predecessorsField = settings.path("predecessorsFieldId").asString(null);
            if (parentField == null || parentField.isBlank()) {
                throw new IllegalStateException("В шаблоне не настроено поле родителя Project Structure");
            }
            if (predecessorsField == null || predecessorsField.isBlank()) {
                throw new IllegalStateException("В шаблоне не настроено поле предшественников Project Structure");
            }
            if (!DEFAULT_MODE.equals(settings.path("defaultMode").asString())
                    || !state.projectStart.equals(settings.path("projectStart").asString())
                    || !Objects.equals(state.projectEnd, settings.path("projectEnd").asString(null))) {
                Map<String, Object> request = new LinkedHashMap<>();
                request.put("parentFieldId", parentField);
                request.put("predecessorsFieldId", predecessorsField);
                request.put("startFieldId", settings.path("startFieldId").asString(null));
                request.put("loadFieldId", settings.path("loadFieldId").asString(null));
                request.put("projectStart", state.projectStart);
                request.put("projectEnd", state.projectEnd);
                request.put("defaultMode", DEFAULT_MODE);
                request.put("version", settings.path("version").isNumber() ? settings.path("version").intValue() : null);
                client.putJson(PLUGIN_REST + "/project/{key}/structure/settings", request, projectKey);
                out.println("Установлен режим ALL_AUTO: даты листовых задач рассчитываются по зависимостям");
            }
            return new StructureFields(parentField, predecessorsField, settings.path("loadFieldId").asString(null));
        }

        private IssueTypes resolveIssueTypes() {
            RemoteProjectWithSchemas project = client.getProject(projectKey);
            if (project.getIssueTypeSchema() == null || project.getIssueTypeSchema().getIssueTypes() == null) {
                throw new IllegalStateException("В проекте " + projectKey + " нет схемы типов задач");
            }
            List<Long> available = project.getIssueTypeSchema().getIssueTypes().stream()
                    .filter(type -> !type.isSubtask())
                    .map(RemoteIssueType::getId)
                    .toList();
            if (available.isEmpty()) {
                throw new IllegalStateException("В проекте " + projectKey + " нет обычных типов задач");
            }
            long rootType = available.getFirst();
            long leafType = rootType;

            JsonNode actions = client.getJson(PLUGIN_REST + "/project/{key}/structure/actions", projectKey).path("actions");
            if (actions.isArray()) {
                for (JsonNode action : actions) {
                    long source = action.path("sourceTypeId").asLong(-1);
                    long target = action.path("targetTypeId").asLong(-1);
                    if (available.contains(source) && available.contains(target)) {
                        rootType = source;
                        leafType = target;
                        break;
                    }
                }
            }
            return new IssueTypes(rootType, leafType);
        }

        private List<Long> resolvePriorities() {
            RemoteProjectWithSchemas project = client.getProject(projectKey);
            if (project.getPrioritySchema() == null || project.getPrioritySchema().getPriorities() == null) {
                return List.of();
            }
            return project.getPrioritySchema().getPriorities().stream().map(RemotePriority::getId).toList();
        }

        private void generateIssues(StructureFields fields, IssueTypes issueTypes, List<Long> priorities) {
            TextPool text = new TextPool(seed);
            ProgressBar progress = new ProgressBar(out, count);
            int alreadyCreated = state.issueKeys.size();
            progress.print(alreadyCreated, alreadyCreated == count ? "уже создано" : "продолжение");
            int leaves = count - roots;
            int leafSequence = 0;
            long started = System.nanoTime();

            for (int rootIndex = 1; rootIndex <= roots; rootIndex++) {
                String rootRef = "root-" + rootIndex;
                String rootKey = state.issueKeys.get(rootRef);
                if (rootKey == null) {
                    Map<String, Object> request = baseRequest(issueTypes.rootType(), priorities, rootIndex,
                            "Этап %02d — %s".formatted(rootIndex, text.sentence()), text.paragraphs(1));
                    rootKey = createIssue(rootRef, request, progress);
                }

                int leafCount = leaves / roots + (rootIndex <= leaves % roots ? 1 : 0);
                String previousRef = null;
                for (int leafIndex = 1; leafIndex <= leafCount; leafIndex++) {
                    leafSequence++;
                    String ref = "task-%04d".formatted(leafSequence);
                    if (!state.issueKeys.containsKey(ref)) {
                        Map<String, Object> request = baseRequest(issueTypes.leafType(), priorities, leafSequence,
                                "Задача %04d — %s".formatted(leafSequence, text.sentence()),
                                "Этап %d, задача %d.%n%n%s".formatted(rootIndex, leafIndex, text.paragraphs(2)));
                        request.put(fields.parentField(), rootKey);
                        int durationWd = 1 + (leafSequence - 1) % 10;
                        request.put("estimate", String.valueOf(durationWd * 8L * 3600L));
                        if (fields.loadField() != null) {
                            request.put(fields.loadField(), 100);
                        }
                        if (previousRef != null) {
                            String previousKey = state.issueKeys.get(previousRef);
                            if (previousKey == null) {
                                throw new IllegalStateException("В состоянии отсутствует предшественник " + previousRef);
                            }
                            request.put(fields.predecessorsField(), List.of(previousKey));
                        }
                        createIssue(ref, request, progress);
                    }
                    previousRef = ref;
                }
            }
            double seconds = (System.nanoTime() - started) / 1e9;
            int createdNow = state.issueKeys.size() - alreadyCreated;
            out.printf("%nСоздано за этот запуск: %d; всего: %d/%d; скорость: %.1f задач/с%n",
                    createdNow, state.issueKeys.size(), count, createdNow / Math.max(seconds, 0.001));
        }

        private Map<String, Object> baseRequest(long issueType, List<Long> priorities, int index,
                                                String summary, String description) {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("project", projectKey);
            request.put("issueType", issueType);
            request.put("summary", summary.length() > 255 ? summary.substring(0, 255) : summary);
            request.put("description", description);
            request.put("assignee", parent.mainCommand.getUser());
            if (!priorities.isEmpty()) {
                request.put("priority", priorities.get(Math.floorMod(index, priorities.size())));
            }
            return request;
        }

        private String createIssue(String ref, Map<String, Object> request, ProgressBar progress) {
            RemoteIssue issue = client.createIssue(request);
            state.issueKeys.put(ref, issue.getKey());
            saveState();
            progress.print(state.issueKeys.size(), issue.getKey());
            return issue.getKey();
        }

        private Integer finish() {
            JsonNode structure = client.getJson(PLUGIN_REST + "/project/{key}/structure?sync=true", projectKey);
            int total = structure.path("summary").path("total").asInt(-1);
            Path summaryPath = statePath.resolveSibling("summary.json");
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("generatedAt", Instant.now().toString());
            summary.put("server", state.server);
            summary.put("projectKey", projectKey);
            summary.put("projectUrl", state.server + "/view/" + projectKey + "/plugin/prom/structure");
            summary.put("requested", count);
            summary.put("created", state.issueKeys.size());
            summary.put("structureSummary", structure.path("summary"));
            summary.put("issueKeys", state.issueKeys);
            json.writeValue(summaryPath.toFile(), summary);
            out.printf("%nСтруктура: %s/view/%s/plugin/prom/structure%n", state.server, projectKey);
            out.printf("Сводка: %s%n", summaryPath);
            if (total != count) {
                err.printf("Ожидалось %d строк структуры, сервер вернул %d%n", count, total);
                return 1;
            }
            out.printf("Проверка: сервер вернул %d строк структуры%n", total);
            return 0;
        }

        private void saveState() {
            state.updatedAt = Instant.now().toString();
            try {
                Path tmp = statePath.resolveSibling("state.json.tmp");
                json.writeValue(tmp.toFile(), state);
                Files.move(tmp, statePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        private record StructureFields(String parentField, String predecessorsField, String loadField) {
        }

        private record IssueTypes(long rootType, long leafType) {
        }

        public static class State {
            public String server;
            public String projectKey;
            public String projectName;
            public long templateId;
            public Long regionId;
            public Long portfolioId;
            public Long customerId;
            public String projectStart;
            public String projectEnd;
            public int count;
            public int roots;
            public long seed;
            public boolean projectCreated;
            public String createdAt;
            public String updatedAt;
            public Map<String, String> issueKeys = new LinkedHashMap<>();
        }
    }
}
