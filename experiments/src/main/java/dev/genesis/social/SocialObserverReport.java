package dev.genesis.social;

import dev.genesis.core.social.DecisionTrace;
import dev.genesis.core.social.MotivationSystem;
import dev.genesis.core.social.PersonalMemory;
import dev.genesis.core.social.SocialSimulation;
import dev.genesis.core.social.SocialState;
import dev.genesis.core.social.power.AutonomySystem;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** One offline, deterministic observer page. It never reconstructs an unrecorded decision trace. */
public final class SocialObserverReport {
    public static final int MAX_SCENARIOS = 32;

    private SocialObserverReport() { }

    /** Writes observer.html under an existing or newly created experiment output directory. */
    public static void write(Path output, List<SocialState> states) throws IOException {
        Objects.requireNonNull(output, "output");
        String page = render(states); // Validate everything before replacing the previous report.
        Files.createDirectories(output);
        ReportFiles.write(output.resolve("observer.html"), page);
    }

    /** Named checkpoints allow the same settlement to be observed at different lifecycle stages. */
    public record Snapshot(String label, SocialState state) {
        public Snapshot {
            Objects.requireNonNull(label, "label");
            Objects.requireNonNull(state, "state");
            if (label.isBlank() || label.length() > 160)
                throw new IllegalArgumentException("Invalid observer snapshot label");
        }
    }

    public static void writeNamed(Path output, List<Snapshot> snapshots) throws IOException {
        Objects.requireNonNull(output, "output");
        String page = renderNamed(snapshots);
        Files.createDirectories(output);
        ReportFiles.write(output.resolve("observer.html"), page);
    }

    static String render(List<SocialState> states) {
        return renderNamed(List.copyOf(states).stream().map(state -> new Snapshot(
                "seed " + state.seed() + " · " + state.condition()
                        + " · память " + (state.memoryEnabled() ? "вкл" : "выкл")
                        + " · " + state.foragingPolicy(), state)).toList());
    }

    static String renderNamed(List<Snapshot> states) {
        List<Snapshot> snapshots = List.copyOf(states);
        if (snapshots.isEmpty() || snapshots.size() > MAX_SCENARIOS)
            throw new IllegalArgumentException("Observer requires 1..32 final snapshots");
        List<Object> scenarios = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (Snapshot snapshot : snapshots) {
            SocialState state = snapshot.state();
            SocialSimulation.restore(state); // Same accounting and reference checks as runtime restore.
            String name = snapshot.label();
            if (!names.add(name)) throw new IllegalArgumentException("Duplicate observer scenario");
            List<Object> patches = new ArrayList<>();
            for (var patch : state.patches()) {
                patches.add(object("id", patch.id(), "resource", patch.resource().name(),
                        "x", patch.position().x(), "z", patch.position().z(), "amount", patch.remaining()));
            }
            scenarios.add(object("name", name, "seed", Long.toString(state.seed()), "tick", state.tick(),
                    "condition", state.condition().name(), "memory", state.memoryEnabled(),
                    "foragingPolicy", state.foragingPolicy().name(),
                    "worldPatches", patches,
                    "lifecycle", lifecycleView(state),
                    "dynamics", dynamicsView(state),
                    "residents", state.residents().stream().map(SocialObserverReport::residentView).toList(),
                    "metrics", object("trades", state.metrics().trades(), "gifts", state.metrics().gifts(),
                            "refusals", state.metrics().refusals(), "moves", state.metrics().moves(),
                            "pressuredTransfers", state.metrics().pressuredTransfers())));
        }
        return PAGE.replace("/*__GENESIS_DATA__*/", json(scenarios));
    }

    private static Map<String, Object> lifecycleView(SocialState state) {
        var life = state.lifecycle();
        return object("enabled", life.config().ticksPerMonth() > 0, "month", life.month(),
                "ticksPerMonth", life.config().ticksPerMonth(), "startedAtTick", life.startedAtTick(),
                "ageLimitMonths", life.config().ageLimitMonths(),
                "plans", life.plans().stream().map(plan -> object(
                        "id", plan.proposal().id(), "route", plan.proposal().route().name(),
                        "createdMonth", plan.createdMonth(), "dueMonth", plan.dueMonth(),
                        "status", plan.status().name(), "child", plan.childId(),
                        "resolvedMonth", plan.resolvedMonth(), "resolution", plan.resolution().name(),
                        "autonomous", state.dynamics().autonomousPlanIds().contains(plan.proposal().id()))).toList(),
                "families", life.families().stream().map(family -> object(
                        "child", family.childId(), "caregivers", family.caregiverIds(),
                        "geneticContributors", family.geneticContributorIds(), "gestational", family.gestationalId(),
                        "birthMonth", family.birthMonth(), "careSinceMonth", family.careSinceMonth(),
                        "adopted", family.adopted())).toList(),
                "deaths", life.deaths().stream().map(death -> object(
                        "resident", death.residentId(), "month", death.month(),
                        "tick", death.tick(), "cause", death.cause().name())).toList());
    }

    private static Map<String, Object> dynamicsView(SocialState state) {
        var dynamics = state.dynamics();
        var ledger = state.ledger();
        return object("enabled", dynamics.config().enabled(), "regime", dynamics.config().regime().name(),
                "autonomousFamilies", dynamics.config().autonomousFamilies(),
                "cycles", dynamics.renewalCycles(), "autonomousPlans", dynamics.autonomousPlans(),
                "foodInitial", ledger.initialFood(), "waterInitial", ledger.initialWater(),
                "foodGenerated", dynamics.foodGenerated(), "waterGenerated", dynamics.waterGenerated(),
                "foodLost", dynamics.foodLost(), "waterLost", dynamics.waterLost(),
                "foodConsumed", ledger.foodConsumed(), "waterConsumed", ledger.waterConsumed(),
                "foodHeld", state.residents().stream().mapToLong(r -> r.inventory().food()).sum(),
                "waterHeld", state.residents().stream().mapToLong(r -> r.inventory().water()).sum(),
                "foodPatch", state.patches().stream().filter(p -> p.resource() == SocialState.Resource.FOOD).mapToLong(SocialState.Patch::remaining).sum(),
                "waterPatch", state.patches().stream().filter(p -> p.resource() == SocialState.Resource.WATER).mapToLong(SocialState.Patch::remaining).sum(),
                "decisions", dynamics.decisions().stream().map(d -> object(
                        "actor", d.actorId(), "partner", d.partnerId(), "tick", d.tick(), "willing", d.willing(),
                        "reason", d.reason().name(), "proposal", d.proposalId())).toList());
    }

    /** Resident data, with objective biology explicitly separate from personal knowledge. */
    static Map<String, Object> residentView(SocialState.Resident resident) {
        List<Object> patches = new ArrayList<>();
        for (var patch : resident.knownPatches()) {
            patches.add(object("id", patch.patchId(), "resource", patch.resource().name(),
                    "x", patch.position().x(), "z", patch.position().z(),
                    "amount", patch.lastAmount(), "observedAt", patch.observedAt()));
        }
        List<Object> memory = new ArrayList<>();
        for (var entry : resident.memory().entries()) {
            memory.add(object("sequence", entry.sequence(), "event", eventView(entry.event()),
                    "provenance", entry.provenance().name(), "source", entry.source(),
                    "observedAt", entry.observedAt()));
        }
        List<Object> knowledge = new ArrayList<>();
        for (var claim : resident.knowledge().claims()) {
            knowledge.add(object("event", eventView(claim.event()), "provenance", claim.provenance().name(),
                    "source", claim.source(), "learnedAt", claim.learnedAt(), "confidence", claim.confidence()));
        }
        List<Object> relations = new ArrayList<>();
        resident.relationships().relationships().forEach((id, relation) ->
                relations.add(object("other", id, "trust", relation.trust(),
                        "gratitude", relation.gratitude(), "updatedAt", relation.updatedAt())));
        List<Object> beliefs = new ArrayList<>();
        resident.beliefs().beliefs().forEach((topic, estimate) ->
                beliefs.add(object("topic", topic.name(), "probability", estimate.probability(),
                        "confidence", estimate.confidence(), "positive", estimate.positiveEvidence(),
                        "negative", estimate.negativeEvidence(), "updatedAt", estimate.updatedAt())));
        String intention = resident.alive()
                ? MotivationSystem.decide(new MotivationSystem.Needs(resident.hunger(), resident.thirst(),
                resident.fatigue(), resident.health()), resident.inventory().food(),
                resident.inventory().water(), resident.beliefs()).name() : "NONE";
        if (resident.alive() && resident.biology().ageKnown() && !resident.biology().isAdult())
            intention = "DEPENDENT_CARE";
        var biology = resident.biology();
        var functions = biology.familyFunctionIndices();
        var decision = resident.lastDecision();
        return object("id", resident.id(), "x", resident.position().x(), "z", resident.position().z(),
                "alive", resident.alive(), "health", resident.health(), "hunger", resident.hunger(),
                "thirst", resident.thirst(), "fatigue", resident.fatigue(),
                "food", resident.inventory().food(), "water", resident.inventory().water(),
                "lastAction", resident.lastAction(), "intention", intention,
                "decisionTrace", resident.decisionTrace().entries().stream().map(SocialObserverReport::traceView).toList(),
                "traceCapacity", DecisionTrace.CAPACITY, "traceNextSequence", resident.decisionTrace().nextSequence(),
                "nextSocialTick", resident.nextSocialTick(), "knownPatches", patches,
                "memory", memory, "knowledge", knowledge, "relationships", relations, "beliefs", beliefs,
                "biology", object("ageMonths", biology.ageMonths(), "adult", biology.isAdult(),
                        "sexDevelopment", biology.sexDevelopment().name(),
                        "orientation", biology.sexualOrientation().name(),
                        "producesOva", biology.reproductiveCapabilities().producesOva(),
                        "producesSperm", biology.reproductiveCapabilities().producesSperm(),
                        "canGestate", biology.reproductiveCapabilities().canGestate(),
                        "ovaIndex", functions.ova(), "spermIndex", functions.sperm(), "gestationIndex", functions.gestation(),
                        "genotypeSpecified", biology.genotype().specified()),
                "autonomy", contextView(resident.autonomy()),
                "lastDecision", object("proposalId", decision.proposalId(), "counterpart", decision.counterpartId(),
                        "tick", decision.tick(), "choice", decision.choice().name(), "reason", decision.reason().name(),
                        "economicallyWilling", decision.economicallyWilling(),
                        "contextAtDecision", contextView(decision.contextAtDecision())));
    }

    private static Map<String, Object> contextView(AutonomySystem.Context context) {
        return object("source", context.sourceId(), "independence", context.independence(),
                "confidence", context.confidence(), "dependency", context.dependency(),
                "perceivedThreat", context.perceivedThreat(), "socialSupport", context.socialSupport(),
                "authorityTrust", context.authorityTrust(), "resistance", context.resistance());
    }

    private static Map<String, Object> traceView(DecisionTrace.Entry entry) {
        var context = entry.context();
        var needs = context.needs();
        return object("sequence", entry.sequence(), "tick", entry.tick(), "goal", entry.goal().name(),
                "action", entry.action().name(), "reason", entry.reason().name(),
                "targetResident", entry.targetResidentId(), "targetPatch", entry.targetPatchId(), "proposal", entry.proposalId(),
                "context", object("x", context.position().x(), "z", context.position().z(),
                        "hunger", needs.hunger(), "thirst", needs.thirst(), "fatigue", needs.fatigue(), "health", needs.health(),
                        "food", context.inventory().food(), "water", context.inventory().water(),
                        "cooperationBelief", context.cooperationBelief(), "exchangeBelief", context.exchangeBelief(),
                        "knownPatchCount", context.knownPatchCount(), "partnerTrust", context.partnerTrust(),
                        "otherFood", context.otherFood(), "otherWater", context.otherWater(),
                        "patchAmount", context.patchAmount(), "patchObservedAt", context.patchObservedAt(),
                        "careEvidence", context.careEvidence().stream().map(care -> careEvidenceView(care, entry.tick())).toList(),
                        "autonomy", contextView(context.autonomy())));
    }

    private static Map<String, Object> careEvidenceView(SocialState.CareObservation care, long decisionTick) {
        long ageAtDecision = decisionTick - care.observedAt();
        return object("dependent", care.dependentId(), "observedAt", care.observedAt(),
                "lastKnownX", care.position().x(), "lastKnownZ", care.position().z(),
                "observerX", care.observerPosition().x(), "observerZ", care.observerPosition().z(),
                "observedHunger", care.hunger(), "observedThirst", care.thirst(),
                "observedFood", care.inventory().food(), "observedWater", care.inventory().water(),
                "observedAlive", care.alive(), "observedDependent", care.dependent(),
                "ageAtDecision", ageAtDecision,
                "recheckDueAtDecision", ageAtDecision >= SocialSimulation.CARE_RECHECK_TICKS);
    }

    private static Map<String, Object> eventView(PersonalMemory.Event event) {
        // A retained account, not an observer lookup. In particular, no global witness list is added.
        return object("id", event.id(), "tick", event.tick(), "kind", event.kind().name(),
                "actor", event.actor(), "target", event.target(), "food", event.food(), "water", event.water());
    }

    private static Map<String, Object> object(Object... fields) {
        LinkedHashMap<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < fields.length; i += 2) result.put((String) fields[i], fields[i + 1]);
        return result;
    }

    static String json(Object value) {
        if (value instanceof String text) return quote(text);
        if (value instanceof Number || value instanceof Boolean) return value.toString();
        if (value instanceof List<?> list)
            return "[" + String.join(",", list.stream().map(SocialObserverReport::json).toList()) + "]";
        if (value instanceof Map<?, ?> map) {
            List<String> entries = new ArrayList<>();
            map.forEach((key, item) -> entries.add(quote((String) key) + ":" + json(item)));
            return "{" + String.join(",", entries) + "}";
        }
        throw new IllegalArgumentException("Unsupported observer data value");
    }

    private static String quote(String text) {
        StringBuilder result = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char character = text.charAt(i);
            switch (character) {
                case '"' -> result.append("\\\"");
                case '\\' -> result.append("\\\\");
                case '\n' -> result.append("\\n");
                case '\r' -> result.append("\\r");
                case '\t' -> result.append("\\t");
                case '\b' -> result.append("\\b");
                case '\f' -> result.append("\\f");
                // Escape HTML delimiters even inside application/json, so a string cannot close script.
                case '<' -> result.append("\\u003c");
                case '>' -> result.append("\\u003e");
                case '&' -> result.append("\\u0026");
                case '\u2028' -> result.append("\\u2028");
                case '\u2029' -> result.append("\\u2029");
                default -> {
                    if (character < 0x20 || Character.isSurrogate(character)) {
                        String hex = Integer.toHexString(character);
                        result.append("\\u").append("0".repeat(4 - hex.length())).append(hex);
                    } else result.append(character);
                }
            }
        }
        return result.append('"').toString();
    }

    private static final String PAGE = """
            <!doctype html>
            <html lang="ru">
            <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'none'; base-uri 'none'; form-action 'none'">
            <title>Genesis · Наблюдатель общества</title>
            <style>
            :root{color-scheme:dark;--bg:#111918;--panel:#1a2523;--line:#33433f;--text:#eef4ed;--muted:#a9bbb1;
            --mint:#a7d5aa;--food:#c4b75e;--water:#79b4d1;--accent:#e5c28b}
            *{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--text);font:15px/1.5 system-ui,sans-serif}
            main{max-width:1450px;margin:auto;padding:32px 26px 64px}header{display:flex;justify-content:space-between;gap:30px;align-items:start}
            .eyebrow{color:var(--mint);font-size:12px;letter-spacing:.16em;font-weight:700}h1{font-size:clamp(26px,4vw,40px);line-height:1.2;margin:8px 0 12px}
            h2{font-size:18px;margin:0 0 14px}h3{font-size:15px;margin:0 0 8px}p{margin:8px 0}.muted{color:var(--muted)}
            .badge{white-space:nowrap;border:1px solid var(--line);padding:8px 12px;border-radius:20px;font-size:12px;color:var(--mint)}
            .notice{margin:22px 0;padding:14px 18px;border-left:3px solid var(--accent);background:#2a2b22;color:#e0ddc9}
            .controls{display:grid;grid-template-columns:2fr 1fr 1fr;gap:16px;margin:22px 0}
            label{display:block;font-size:12px;color:var(--muted);margin-bottom:7px}
            select,button{font:inherit;color:var(--text);background:#23312d;border:1px solid #506158;border-radius:7px}
            select{width:100%;padding:11px 12px}button{cursor:pointer}button:hover{background:#3d5247}
            select:focus-visible,button:focus-visible{outline:3px solid var(--accent);outline-offset:2px}
            .layout{display:grid;grid-template-columns:minmax(380px,1fr) minmax(400px,1.12fr);gap:20px;align-items:start}
            .panel{background:var(--panel);border:1px solid var(--line);border-radius:12px;padding:20px;margin-bottom:20px;min-width:0}
            .panel-heading{display:flex;justify-content:space-between;gap:10px;align-items:center}
            .stats{display:grid;grid-template-columns:repeat(4,1fr);gap:12px;margin:18px 0 22px}
            .stat{padding:13px;background:#182420;border:1px solid var(--line);border-radius:8px}
            .stat strong{display:block;font-size:23px;color:var(--mint)}.stat span{font-size:12px;color:var(--muted)}
            .map-scroll{overflow:auto;padding:3px}.map{display:grid;grid-template-columns:repeat(16,minmax(24px,1fr));gap:2px;min-width:414px}
            .cell{position:relative;aspect-ratio:1;background:#27352e;border:1px solid #35463c;border-radius:3px;
            display:flex;align-items:center;justify-content:center;font-size:10px;min-height:24px;padding:0;color:#c9d4ca}
            .cell.unknown{background:#151d1b;border-color:#202c27}.cell.food{background:#494627;color:#f5e49b}
            .cell.water{background:#253f4a;color:#b5e3fc}.cell.exhausted{opacity:.52}
            .cell.selected{outline:2px solid #f7d59d;outline-offset:-2px}.cell.resident{font-weight:800;color:white}
            .cell small{position:absolute;bottom:0;right:2px;font-size:8px;line-height:1}
            .legend{display:flex;gap:16px;flex-wrap:wrap;font-size:12px;margin:14px 0 8px}.food-key{color:var(--food)}.water-key{color:var(--water)}
            .map-caption{font-size:12px;min-height:38px}.needs{display:grid;grid-template-columns:1fr 1fr;gap:14px;margin:18px 0}
            .need-top{display:flex;justify-content:space-between;font-size:13px;margin-bottom:5px}.track{height:7px;background:#35423b;border-radius:8px;overflow:hidden}
            .fill{height:100%;background:var(--mint)}.fill.deficit{background:var(--accent)}.stocks{display:flex;gap:20px;margin:18px 0}
            .stocks strong{font-size:20px}.action{padding:12px 14px;background:#22322b;border-radius:8px;margin:12px 0}
            .action small{display:block;color:var(--muted);margin-bottom:4px}.action code{overflow-wrap:anywhere;color:#ead4aa;font-size:14px}
            .data-scroll{overflow:auto;max-height:420px}table{width:100%;border-collapse:collapse;font-size:12px}
            th{text-align:left;color:var(--muted);font-weight:500;padding:10px 8px;position:sticky;top:0;background:var(--panel)}
            td{padding:10px 8px;border-top:1px solid var(--line);vertical-align:top}td:first-child{padding-left:0}th:first-child{padding-left:0}
            .tag{font-size:10px;color:#bcdbc5;white-space:nowrap}.tag.hearsay{color:#e7c68d}
            .empty{padding:15px 0;color:var(--muted);font-size:13px}.footer{font-size:12px;color:var(--muted);margin-top:22px}
            details{border-top:1px solid var(--line);padding-top:12px;margin-top:14px}summary{cursor:pointer;color:var(--mint)}
            @media(max-width:1000px){.layout{grid-template-columns:1fr}.controls{grid-template-columns:1fr 1fr}.controls>div:first-child{grid-column:1/-1}}
            @media(max-width:560px){main{padding:20px 14px 40px}.panel{padding:14px}header{display:block}.badge{display:inline-block;margin-top:10px}
            .controls{grid-template-columns:1fr}.stats{grid-template-columns:1fr 1fr}.needs{gap:10px}}
            </style>
            </head>
            <body><main>
            <header><div><div class="eyebrow">GENESIS / SOCIAL LABORATORY</div><h1>Жизнь поселения</h1>
            <p class="muted">Что осталось в памяти и как различается опыт жителей.</p></div><div class="badge">Локальный отчёт · без сети</div></header>
            <div class="notice"><strong>Сохранённые снимки.</strong> Выберите сценарий или момент времени. Во время испытания обновляйте страницу после контрольной записи.
            У каждого жителя сохранены последние 32 выбранные попытки действий: цель, причина и сведения до действия. Это журнал наблюдателя, а не память, доступная самому жителю.</div>
            <section class="controls" aria-label="Выбор наблюдения">
            <div><label for="scenario">Сценарий / момент времени</label><select id="scenario"></select></div>
            <div><label for="resident">Житель</label><select id="resident"></select></div>
            <div><label for="perspective">Данные на карте</label><select id="perspective">
            <option value="personal">Личные сведения жителя</option><option value="world">Объективная карта наблюдателя</option></select></div>
            </section>
            <div id="summary" class="stats" aria-live="polite"></div>
            <p id="foraging-policy" class="muted"></p>
            <div class="layout">
            <div>
            <section class="panel"><div class="panel-heading"><h2>Карта 16 × 16</h2><span class="muted" id="map-mode"></span></div>
            <div class="map-scroll"><div class="map" id="map" role="group" aria-label="Карта среды"></div></div>
            <div class="legend"><span class="food-key">Е — еда</span><span class="water-key">В — вода</span><span># — житель</span><span>Тусклый участок — запас 0</span></div>
            <p id="map-caption" class="muted map-caption"></p>
            <p class="muted map-caption">Координаты: x слева направо, z сверху вниз, от 0 до 15. Наведите на клетку для подробностей.</p></section>
            <section class="panel"><h2>Известные участки</h2><p class="muted">Последние личные наблюдения; запас мог измениться.</p><div id="patches"></div></section>
            <section class="panel"><h2>Среда и баланс ресурсов</h2><p class="muted" id="ecology-status"></p><div id="resource-balance"></div>
            <p class="muted">Начальный запас + появилось = участки + инвентари + потреблено + утрачено. Инвентари включают имущество умерших.</p></section>
            <section class="panel"><h2>Отношения</h2><p class="muted">Направленные оценки выбранного жителя. Нулевая оценка означает нейтральность, а не дружбу.</p><div id="relations"></div></section>
            <section class="panel"><h2>Убеждения по опыту</h2><p class="muted">Две оценки правил, не свободно сформулированное мировоззрение.</p><div id="beliefs"></div></section>
            <section class="panel"><h2>Время и поколения</h2><p id="lifecycle-clock" class="muted"></p>
            <p class="muted">Данные наблюдателя: происхождение и забота не передают ребёнку память родителей. Источник каждого плана указан в таблице.</p>
            <h3>Происхождение и забота</h3><div id="families"></div>
            <details><summary>Семейные планы</summary><div id="family-plans"></div></details>
            <details><summary>Зарегистрированные смерти</summary><div id="deaths"></div></details></section>
            </div>
            <div>
            <section class="panel"><div class="panel-heading"><h2 id="resident-title"></h2><span id="resident-status" class="badge"></span></div>
            <div id="needs" class="needs"></div><p class="muted">Голод, жажда и усталость: 100% означает максимальный дефицит.</p>
            <div id="stocks" class="stocks"></div>
            <div class="action"><small>Последнее записанное действие</small><code id="last-action"></code></div>
            <div class="action"><small>Оценка текущей потребности по правилам</small><strong id="intention"></strong></div>
            <p class="muted">Эта оценка вычислена из текущего снимка. Она не объясняет прошлое действие и не гарантирует следующий поступок. Записанная цель показана в истории ниже.</p>
            <p class="muted" id="social-time"></p></section>
            <section class="panel"><h2>Записанная история решений</h2><p class="muted" id="trace-scope"></p>
            <p class="muted">Новые записи сверху. Выбранная попытка не гарантирует успех: предложение может быть отклонено. Контекст зафиксирован до действия; прежние решения из старых сохранений не восстанавливаются задним числом.</p>
            <p class="muted">Свидетельство ухода — личное наблюдение до решения, а не текущее состояние ребёнка. Его давность показана на момент выбора. Даже свежее наблюдение не гарантирует, что ребёнок остаётся на прежнем месте.</p>
            <div id="decision-trace"></div></section>
            <section class="panel"><h2>Биологический профиль</h2>
            <p class="muted">Объективные данные наблюдателя, не знания жителя. Условные индексы взрослой семейной модели не являются диагнозом или вероятностью беременности. Для несовершеннолетних и неизвестного возраста допуск закрыт: нулевой индекс не означает бесплодие. Возраст меняется только при включённом календаре.</p>
            <div id="biology"></div></section>
            <section class="panel"><h2>Решения о семье</h2><p class="muted">Сохранённые оценки выбранного взрослого по экспериментальным правилам, не романтические отношения или обученная психология. У мира хранится хвост из 64 решений.</p><div id="family-decisions"></div></section>
            <section class="panel"><h2>Последнее решение по чужому предложению</h2>
            <p class="muted">Зафиксированная оценка по правилам. Выгодность предложения и свобода выбора рассматриваются отдельно; это не объяснение последнего перемещения.</p>
            <div id="decision"></div><details><summary>Контекст во время решения</summary><div id="decision-context"></div></details>
            <details><summary>Текущая самостоятельность и давление</summary><p class="muted">Может отличаться от прошлого контекста. Давление задаётся отдельным вмешательством в эксперимент.</p><div id="autonomy"></div></details></section>
            <section class="panel"><h2>Личная память</h2><p class="muted">DIRECT — собственное наблюдение; HEARSAY — полученный рассказ. Новые записи сверху; хранится не более 64.</p><div id="memories"></div></section>
            <section class="panel"><h2>Утверждения о событиях</h2><p class="muted">Источник, время усвоения и уверенность принадлежат выбранному жителю. Рассказ не становится подтверждённым из-за повторения.</p><div id="knowledge"></div></section>
            </div></div>
            <details><summary>Границы этого наблюдения</summary>
            <p class="muted">Возобновление ресурсов и самостоятельные семейные предложения включаются отдельно; их режим указан в разделе среды. Карта не является Minecraft.
            В режиме личных сведений скрыты неизвестные участки и текущие позиции остальных жителей.
            Объективная карта доступна только исследователю; она не передаёт сведения агентам.
            Снимок не содержит полной хронологии, списка обдуманных вариантов, обещаний или законов. Поколения показаны только для выполненных семейных планов.</p>
            <p class="muted">Когда социальная память отключена, личные сведения о ресурсах и наблюдения ухода сохраняются, но социальный опыт, рассказы и оценки не накапливаются.
            Данные страницы встроены в файл; сервер, облако и внешние библиотеки не нужны.</p>
            </details>
            <p class="footer">Genesis · проверяемая модель поведения по явным правилам. Результаты не доказывают человеческую психологию или появление общественных институтов.</p>
            <noscript><p>Для просмотра встроенного отчёта включите JavaScript в локальном браузере.</p></noscript>
            </main>
            <script id="genesis-data" type="application/json">/*__GENESIS_DATA__*/</script>
            <script>
            'use strict';
            const data=JSON.parse(document.getElementById('genesis-data').textContent);
            const byId=id=>document.getElementById(id);
            const el=(tag,text,cls)=>{const e=document.createElement(tag);if(text!==undefined)e.textContent=String(text);if(cls)e.className=cls;return e;};
            const pct=n=>(n*100).toFixed(1)+'%';
            const num=n=>n.toFixed(3);
            const resource=r=>r==='FOOD'?'еда':'вода';
            const goals={SATISFY_THIRST:'Утолить жажду',SATISFY_HUNGER:'Утолить голод',REST:'Отдохнуть',
              BUILD_RESERVE:'Пополнить личные запасы',EXPLORE:'Исследовать',CONSIDER_EXCHANGE:'Рассмотреть обмен',
              CARE_FOR_DEPENDENT:'Помочь подопечному',WAIT_FOR_CARE:'Дождаться заботы',
              RESPOND_TO_PROPOSAL:'Оценить предложение',SHARE_INFORMATION:'Передать известие',
              DEPENDENT_CARE:'Детский режим: питание и отдых, снабжение от взрослых',NONE:'Нет: житель умер'};
            const traceActions={CONSUME_WATER:'Выпить воду',CONSUME_FOOD:'Поесть',REST:'Отдохнуть',WAIT_FOR_CARE:'Ожидать заботы',
              MOVE_TO_DEPENDENT:'Подойти к подопечному',OFFER_CARE:'Предложить помощь подопечному',REQUEST_RESOURCE:'Попросить ресурс',
              CHECK_DEPENDENT:'Перепроверить сведения о подопечном',
              OFFER_GIFT:'Предложить подарок',OFFER_BARTER:'Предложить обмен',ACCEPT_PROPOSAL:'Принять предложение',
              REFUSE_PROPOSAL:'Отказать',SEEK_SUPPORT:'Выбрать поиск поддержки',COMPLY_UNDER_PRESSURE:'Уступить при давлении',
              MOVE_TO_PATCH:'Идти к известному участку',RECHECK_PATCH:'Проверить истощённый участок',HARVEST:'Добыть ресурс',
              EXPLORE:'Исследовать',SHARE_MEMORY:'Рассказать о событии'};
            const topics={COOPERATION:'Готовность к сотрудничеству',EXCHANGE_BENEFIT:'Польза обмена'};
            const kinds={GATHER:'Добыча',CONSUME:'Потребление',REQUEST:'Просьба',GIFT:'Подарок',TRADE:'Обмен',
              REFUSAL:'Отказ',PRESSURED_TRANSFER:'Передача при давлении',PROMISE:'Обещание',PROMISE_KEPT:'Обещание выполнено',PROMISE_BROKEN:'Обещание нарушено'};
            const choices={NONE:'Нет записанного решения',VOLUNTARY:'Принято без сработавшего давления',
              PRESSURED_COMPLIANCE:'Уступка при давлении',REFUSAL:'Отказ',SEEK_SUPPORT:'Выбрана попытка искать поддержку'};
            const reasons={NONE:'Нет решения',BENEFICIAL_EXCHANGE:'Обмен улучшает оценку запасов',
              CAN_SPARE_RESOURCE:'Есть запас для помощи',ACCEPTING_HELP:'Получение безусловной помощи',
              PROTECTING_RESERVE:'Сохранение необходимого запаса',UNFAVOURABLE_EXCHANGE:'Обмен невыгоден',
              NO_SURPLUS:'Нет свободного излишка',LOW_COOPERATION:'Недостаточная готовность помогать',
              INFEASIBLE:'Операция невыполнима',TRUSTED_REQUEST:'Запрос от источника с высоким доверием',
              PRESSURE_WITHOUT_SUPPORT:'Давление преодолело первоначальный отказ',
              PRESSURE_PRESENT:'Предложение выгодно, но присутствует давление; добровольность не установлена',
              ASKING_FOR_SUPPORT:'Предпочтение поиска поддержки',RESISTED_PRESSURE:'Отказ несмотря на давление'};
            const traceReasons={...reasons,OWN_THIRST:'Личная жажда',OWN_HUNGER:'Личный голод',
              FATIGUE_OR_LOW_HEALTH:'Усталость или низкое здоровье',DEPENDENT_NEEDS_CARE:'Нужна забота взрослого',
              DEPENDENT_NEEDS_RESOURCE:'Подопечному нужен ресурс',LOW_PERSONAL_STOCK:'Мал личный запас',
              DEPENDENT_OBSERVATION_STALE:'Личное наблюдение подопечного устарело',
              NEIGHBOR_LACKS_RESOURCE:'Соседу не хватает ресурса',TRADE_SPARE_RESOURCE:'Есть запас для обмена',
              KNOWN_RESOURCE:'Известен подходящий участок',REVISIT_DEPLETED_PATCH:'Перепроверка старого наблюдения',
              NO_KNOWN_RESOURCE:'Неизвестен подходящий участок',RESERVE_SATISFIED:'Запас достаточен',
              CARRY_CAPACITY_REACHED:'Достигнута вместимость',REMEMBERED_EVENT:'Есть событие, о котором можно рассказать'};
            const development={UNSPECIFIED:'Не задано',FEMALE:'Женское',MALE:'Мужское',VARIATION:'Вариация'};
            const orientations={UNSPECIFIED:'Не задана',HETEROSEXUAL:'Гетеросексуальная',HOMOSEXUAL:'Гомосексуальная',
              BISEXUAL:'Бисексуальная',ASEXUAL:'Асексуальная',OTHER:'Другая'};
            function contextRows(c){return [['Источник влияния',c.source<0?'Не задан':'#'+c.source],
              ['Самостоятельность',num(c.independence)],['Уверенность',num(c.confidence)],['Зависимость',num(c.dependency)],
              ['Воспринимаемая угроза',num(c.perceivedThreat)],['Поддержка',num(c.socialSupport)],
              ['Доверие к источнику',num(c.authorityTrust)],['Сопротивление',num(c.resistance)]];}
            function eventLabel(event){return (kinds[event.kind]||event.kind)+' · #'+event.actor+
              (event.target>=0?' → #'+event.target:'')+' · еда '+event.food+', вода '+event.water;}
            function table(id,headers,rows,empty){
              const host=byId(id);host.replaceChildren();
              if(!rows.length){host.append(el('p',empty,'empty'));return;}
              const wrap=el('div',undefined,'data-scroll'),table=el('table'),head=el('thead'),tr=el('tr'),body=el('tbody');
              for(const title of headers){const th=el('th',title);th.scope='col';tr.append(th);}head.append(tr);table.append(head);
              for(const row of rows){const line=el('tr');for(const value of row){const cell=el('td');cell.append(value instanceof Node?value:document.createTextNode(String(value)));line.append(cell);}body.append(line);}
              table.append(body);wrap.append(table);host.append(wrap);
            }
            function provenance(value,source){const p=el('div');p.append(el('div',value,'tag'+(value==='HEARSAY'?' hearsay':'')),el('div','Источник #'+source));return p;}
            function traceContext(entry){
              const c=entry.context,detail=el('details');detail.append(el('summary','Сведения до действия'));
              const rows=[['Позиция',c.x+', '+c.z],['Голод / жажда',pct(c.hunger)+' / '+pct(c.thirst)],
                ['Усталость / здоровье',pct(c.fatigue)+' / '+pct(c.health)],['Личная еда / вода',c.food+' / '+c.water],
                ['Оценка сотрудничества / обмена',pct(c.cooperationBelief)+' / '+pct(c.exchangeBelief)],
                ['Известно участков',c.knownPatchCount]];
              if(entry.targetResident>=0)rows.push(['Участник','#'+entry.targetResident],['Доверие',num(c.partnerTrust)],
                ['Его запас еды / воды при выборе',c.otherFood<0?'Не наблюдался':c.otherFood+' / '+c.otherWater]);
              if(entry.targetPatch>=0)rows.push(['Участок','#'+entry.targetPatch],['Последний известный запас',c.patchAmount],['Время наблюдения','t='+c.patchObservedAt]);
              if(entry.proposal>=0)rows.push(['Предложение','#'+entry.proposal]);
              for(const care of c.careEvidence)rows.push(
                ['Личное наблюдение ухода','#'+care.dependent+' · t='+care.observedAt],
                ['Последнее наблюдённое место ребёнка',care.lastKnownX+', '+care.lastKnownZ],
                ['Место наблюдателя при встрече',care.observerX+', '+care.observerZ],
                ['Давность при выборе',care.ageAtDecision+' шагов · '+(care.recheckDueAtDecision?'требовалась перепроверка по сроку':'срок перепроверки ещё не наступил')],
                ['Наблюдавшиеся голод / жажда',pct(care.observedHunger)+' / '+pct(care.observedThirst)],
                ['Наблюдавшаяся еда / вода',care.observedFood+' / '+care.observedWater],
                ['При встрече жив / зависел от ухода',(care.observedAlive?'да':'нет')+' / '+(care.observedDependent?'да':'нет')]);
              if(entry.goal==='CARE_FOR_DEPENDENT'&&!c.careEvidence.length)
                rows.push(['Личное наблюдение ухода','Не записано; сведения о ребёнке задним числом не восстанавливаются']);
              rows.push(...contextRows(c.autonomy));
              for(const [label,value] of rows)detail.append(el('p',label+': '+value,'muted'));
              return detail;
            }
            function summary(state){
              const host=byId('summary');host.replaceChildren();
              const alive=state.residents.filter(r=>r.alive).length;
              for(const [value,label] of [[state.tick,'Шагов'],[alive+'/'+state.residents.length,'Живы'],[state.metrics.gifts+' / '+state.metrics.pressuredTransfers,'Подарков / передач при давлении'],[state.metrics.trades+' / '+state.metrics.refusals,'Обменов / отказов']]){
                const card=el('div',undefined,'stat');card.append(el('strong',value),el('span',label));host.append(card);
              }
            }
            function renderMap(state,resident){
              const personal=byId('perspective').value==='personal',patches=personal?resident.knownPatches:state.worldPatches;
              const residents=personal?[resident]:state.residents,host=byId('map');host.replaceChildren();
              byId('map-mode').textContent=personal?'Личный взгляд':'Взгляд наблюдателя';
              byId('map-caption').textContent=personal
                ?'Показаны только '+resident.knownPatches.length+' известных участков и положение выбранного жителя. Остальные клетки не содержат сведений о ресурсах.'
                :'Показан реальный остаток ресурсов и все жители после прогона. Эти данные не равны личным знаниям агента.';
              for(let z=0;z<16;z++)for(let x=0;x<16;x++){
                const located=patches.filter(p=>p.x===x&&p.z===z),people=residents.filter(r=>r.x===x&&r.z===z);
                const selected=people.some(r=>r.id===resident.id);
                const cell=el(people.length?'button':'div',undefined,'cell'+(personal&&!located.length&&!selected?' unknown':''));
                let title='('+x+', '+z+')';
                for(const patch of located){cell.classList.add(patch.resource==='FOOD'?'food':'water');if(patch.amount===0)cell.classList.add('exhausted');
                  title+='; участок '+patch.id+': '+resource(patch.resource)+' '+patch.amount+(personal?', наблюдение t='+patch.observedAt:'');}
                if(people.length){cell.classList.add('resident');cell.textContent='#'+people.map(r=>r.id).join('/');
                  title+='; жители '+people.map(r=>'#'+r.id+(r.alive?'':' (умер)')).join(', ');
                  cell.type='button';cell.addEventListener('click',()=>{const next=people[(people.findIndex(r=>r.id===Number(byId('resident').value))+1)%people.length];
                    byId('resident').value=String(next.id);render();});}
                else if(located.length)cell.textContent=located.map(p=>p.resource==='FOOD'?'Е':'В').join('/');
                if(selected)cell.classList.add('selected');
                if(people.length&&located.length)cell.append(el('small',located.map(p=>p.resource==='FOOD'?'Е':'В').join('/')));
                cell.title=title;cell.setAttribute('aria-label',title);host.append(cell);
              }
            }
            function render(){
              const state=data[Number(byId('scenario').value)],resident=state.residents.find(r=>r.id===Number(byId('resident').value));
              byId('foraging-policy').textContent='Правила добычи: '+state.foragingPolicy
                +(state.foragingPolicy==='KNOWN_RESERVE_V1'?' · ограниченный запас другого известного ресурса'
                  :' · только выбранный ресурс');
              summary(state);renderMap(state,resident);
              byId('resident-title').textContent='Житель #'+resident.id+' · ('+resident.x+', '+resident.z+')';
              byId('resident-status').textContent=resident.alive?'Жив':'Умер';
              const needs=byId('needs');needs.replaceChildren();
              for(const [key,title] of [['health','Здоровье'],['hunger','Голод'],['thirst','Жажда'],['fatigue','Усталость']]){
                const wrap=el('div'),top=el('div',undefined,'need-top'),track=el('div',undefined,'track'),fill=el('div',undefined,'fill'+(key==='health'?'':' deficit'));
                top.append(el('span',title),el('span',pct(resident[key])));fill.style.width=pct(resident[key]);track.append(fill);wrap.append(top,track);needs.append(wrap);
              }
              const stocks=byId('stocks');stocks.replaceChildren();
              for(const [value,title] of [[resident.food,'еды'],[resident.water,'воды']]){const stock=el('span');stock.append(el('strong',value),document.createTextNode(' '+title));stocks.append(stock);}
              byId('last-action').textContent=resident.lastAction||'Запись отсутствует';
              byId('intention').textContent=goals[resident.intention]||resident.intention;
              byId('trace-scope').textContent='Сохранено '+resident.decisionTrace.length+' из '+(resident.traceNextSequence-1)
                +' записанных попыток; предел '+resident.traceCapacity+'. Журнал сохраняется и при отключённой социальной памяти, но не участвует в выборе действий.';
              table('decision-trace',['Запись / шаг','Записанная цель','Выбранная попытка','Причина / контекст'],
                resident.decisionTrace.slice().reverse().map(entry=>{
                  const reason=el('div');reason.append(el('span',traceReasons[entry.reason]||entry.reason),traceContext(entry));
                  return ['#'+entry.sequence+' / t='+entry.tick,goals[entry.goal]||entry.goal,traceActions[entry.action]||entry.action,reason];
                }),'История пока пуста: новые решения ещё не записаны, прежние причины не придуманы.');
              byId('social-time').textContent=resident.alive?'Следующее разрешённое рассмотрение общения: t ≥ '+resident.nextSocialTick+'.':'Намерения умершего жителя не вычисляются.';
              const life=state.lifecycle;
              const ecology=state.dynamics;
              byId('ecology-status').textContent=ecology.enabled
                ?(ecology.regime==='NORMAL'?'Обычное возобновление':'Засуха')+' · циклов '+ecology.cycles+' · автономных планов '+ecology.autonomousPlans
                :'Возобновление отключено: используются конечные исходные запасы.';
              table('resource-balance',['Ресурс','Начало','Появилось','Участки','Инвентари','Съедено / выпито','Утрачено'],[
                ['Еда',ecology.foodInitial,ecology.foodGenerated,ecology.foodPatch,ecology.foodHeld,ecology.foodConsumed,ecology.foodLost],
                ['Вода',ecology.waterInitial,ecology.waterGenerated,ecology.waterPatch,ecology.waterHeld,ecology.waterConsumed,ecology.waterLost]
              ],'Нет данных');
              const familyReasons={WILLING:'Готов участвовать',NOT_ADULT:'Взрослый возраст не подтверждён',
                NOT_FAMILIAR:'Недостаточно личных встреч',NEEDS:'Сначала собственные нужды',HEALTH:'Недостаточно здоровья',
                RESERVES:'Нет личного резерва',PRESSURE:'Присутствует давление',HAS_DEPENDENT:'Уже заботится о ребёнке',
                COOLDOWN:'Недавно рассматривал семейный план',ALREADY_COMMITTED:'Уже участвует в ожидающем плане',
                DISTRUST:'Недоверие участнику',WITHDREW:'Отозвал прежнее согласие',AGE_LIMIT:'Близок заданный предел возраста'};
              table('family-decisions',['Шаг','Участник','Решение','Причина по правилам','План'],
                ecology.decisions.filter(d=>d.actor===resident.id).slice().reverse().map(d=>[
                  d.tick,'#'+d.partner,d.willing?'Готов':'Отказ / отзыв',familyReasons[d.reason]||d.reason,d.proposal<0?'—':'#'+d.proposal]),
                ecology.autonomousFamilies?'В сохранённом хвосте нет семейных решений этого жителя.':'Автономное рассмотрение семьи отключено.');
              byId('lifecycle-clock').textContent=life.enabled
                ?'Месяц '+life.month+' · '+life.ticksPerMonth+' шагов на месяц. Это ускоренный игровой календарь, не модель реальной физиологии.'
                :'Календарь отключён: возраст и прежнее поведение сохраняются.';
              const ids=values=>values.length?values.map(id=>'#'+id).join(', '):'Неизвестны';
              table('families',['Ребёнок','Заботятся','Генетическое происхождение','Вынашивавший / месяц рождения'],
                life.families.map(f=>['#'+f.child+(f.adopted?' · усыновление':''),ids(f.caregivers),ids(f.geneticContributors),
                  (f.gestational<0?'Неизвестен':'#'+f.gestational)+' / '+(f.birthMonth<0?'неизвестен':f.birthMonth)]),
                'В этом снимке нет зарегистрированных семейных связей.');
              const planStatuses={PENDING:'Ожидает',BORN:'Рождение зарегистрировано',ADOPTED:'Забота передана',REVOKED:'Согласие отозвано',CANCELLED:'План отменён'};
              const resolutions={NONE:'Ожидание срока',COMPLETED:'Проверки пройдены',WITHDRAWN:'Участник отозвал согласие',
                NOT_ALIVE:'Участник умер',NOT_ADULT:'Взрослый возраст не подтверждён',NO_FREE_AGREEMENT:'Нет свободного согласия',
                PRESSURE:'Присутствует давление',RESOURCES:'Недостаточно начального запаса',CAPACITY:'Достигнут предел населения',
                FUNCTION_UNAVAILABLE:'Не установлены необходимые функции',UNSUPPORTED_GENOTYPE:'Комбинация не поддерживается учебной генетикой',
                CHILD_INELIGIBLE:'Нет условий передачи заботы',GESTATION_BUSY:'Участник занят в другом плане',CLOSE_KIN:'Ограничение известного близкого родства'};
              table('family-plans',['План','Срок, месяц','Состояние','Основание','Ребёнок'],
                life.plans.map(p=>['#'+p.id+' · '+(p.autonomous?'Решения жителей':'Задан экспериментатором')+' · '+(p.route==='ADOPTION'?'Усыновление':'Биологический путь'),
                  p.dueMonth,planStatuses[p.status]||p.status,resolutions[p.resolution]||p.resolution,p.child<0?'—':'#'+p.child]),'Семейных планов нет.');
              table('deaths',['Житель','Месяц / шаг','Причина в модели'],
                life.deaths.map(d=>['#'+d.resident,d.month+' / '+d.tick,d.cause==='AGE_LIMIT'?'Заданный предел возраста':'Последствия неудовлетворённых нужд']),
                'Нет зарегистрированных смертей после включения календаря.');
              const b=resident.biology,d=resident.lastDecision;
              const capability=value=>value?'Задана':'Не установлена / отсутствует';
              table('biology',['Поле','Значение'],[
                ['Возраст',b.ageMonths<0?'Неизвестен':Math.floor(b.ageMonths/12)+' лет, '+b.ageMonths%12+' мес.'],
                ['Половое развитие',development[b.sexDevelopment]||b.sexDevelopment],
                ['Сексуальная ориентация',orientations[b.orientation]||b.orientation],
                ['Функция яйцеклеток',capability(b.producesOva)+' · индекс '+num(b.ovaIndex)],
                ['Функция сперматозоидов',capability(b.producesSperm)+' · индекс '+num(b.spermIndex)],
                ['Гестационная функция',capability(b.canGestate)+' · индекс '+num(b.gestationIndex)],
                ['Учебные генетические маркеры',b.genotypeSpecified?'Заданы; не реальные гены':'Не заданы']
              ],'Профиль отсутствует.');
              table('decision',['Поле','Записанное значение'],d.choice==='NONE'?[]:[
                ['Предложение','#'+d.proposalId+' от #'+d.counterpart+' · t='+d.tick],
                ['Решение',choices[d.choice]||d.choice],['Причина',reasons[d.reason]||d.reason],
                ['Экономически приемлемо',d.economicallyWilling?'Да':'Нет']
              ],'Житель ещё не оценивал чужого предложения.');
              table('decision-context',['Фактор','Значение'],d.choice==='NONE'?[]:contextRows(d.contextAtDecision),'Нет контекста решения.');
              table('autonomy',['Фактор','Значение сейчас'],contextRows(resident.autonomy),'Нет контекста.');
              table('patches',['Участок','Координаты','Последний запас','Наблюдение'],resident.knownPatches.map(p=>['#'+p.id+' · '+resource(p.resource),p.x+', '+p.z,p.amount,'t='+p.observedAt]),'Житель ещё не видел ресурсных участков.');
              table('relations',['К кому','Доверие','Благодарность','Обновлено'],resident.relationships.map(r=>['#'+r.other,num(r.trust),num(r.gratitude),'t='+r.updatedAt]),'Нет накопленных оценок отношений. Исходное отношение ко всем нейтральное.');
              table('beliefs',['Тема','Оценка','Уверенность','Опыт + / −'],resident.beliefs.map(b=>[topics[b.topic]||b.topic,pct(b.probability),pct(b.confidence),num(b.positive)+' / '+num(b.negative)]),'Нет оценок.');
              table('memories',['Событие','Происхождение','Время'],[...resident.memory].reverse().map(m=>[eventLabel(m.event),provenance(m.provenance,m.source),'#'+m.event.id+' · t='+m.event.tick+'; записано t='+m.observedAt]),
                state.memory?'Личная память пока пуста.':'Социальная память отключена в этом сценарии.');
              table('knowledge',['Утверждение','Происхождение','Уверенность / время'],[...resident.knowledge].reverse().map(k=>[eventLabel(k.event),provenance(k.provenance,k.source),pct(k.confidence)+' · t='+k.learnedAt]),
                state.memory?'Утверждения пока не сформированы.':'Накопление социальных утверждений отключено.');
            }
            function chooseScenario(){
              const old=byId('resident').value,select=byId('resident');select.replaceChildren();
              for(const resident of data[Number(byId('scenario').value)].residents){const option=el('option','#'+resident.id+(resident.alive?'':' · умер'));option.value=String(resident.id);select.append(option);}
              if([...select.options].some(o=>o.value===old))select.value=old;
              render();
            }
            data.forEach((state,index)=>{const option=el('option',state.name);option.value=String(index);byId('scenario').append(option);});
            if(data.every(s=>s.seed===data[0].seed&&s.condition===data[0].condition&&s.memory===data[0].memory
              &&s.foragingPolicy===data[0].foragingPolicy)){
              byId('scenario').value=String(data.length-1);
            }
            byId('scenario').addEventListener('change',chooseScenario);
            byId('resident').addEventListener('change',render);
            byId('perspective').addEventListener('change',render);
            chooseScenario();
            </script></body></html>
            """;
}
