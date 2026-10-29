package dev.genesis.social;

import dev.genesis.core.social.DecisionTrace;
import dev.genesis.core.social.PersonalMemory;
import dev.genesis.core.social.SocialSimulation;
import dev.genesis.core.social.SocialState;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/** Bounded offline entry page linking actual evidence, with a clearly observer-only event preview. */
final class SocialExperimentIndex {
    static final int MAX_PREVIEW_EVENTS = 32;

    private SocialExperimentIndex() { }

    static String render(List<SocialState> initials, List<SocialState> finals) {
        initials = List.copyOf(initials); finals = List.copyOf(finals);
        if (initials.isEmpty() || initials.size() != finals.size() || initials.size() > SocialObserverReport.MAX_SCENARIOS)
            throw new IllegalArgumentException("Index requires matching initial/final scenarios within observer bounds");
        StringBuilder rows = new StringBuilder(), previews = new StringBuilder();
        var names = new HashSet<String>();
        for (int index = 0; index < initials.size(); index++) {
            SocialState initial = initials.get(index), state = finals.get(index);
            if (initial.tick() != 0 || state.tick() < 1 || initial.seed() != state.seed()
                    || initial.condition() != state.condition() || initial.memoryEnabled() != state.memoryEnabled()
                    || initial.foragingPolicy() != state.foragingPolicy())
                throw new IllegalArgumentException("Initial and final scenario identities differ");
            String name = name(state);
            if (!names.add(name)) throw new IllegalArgumentException("Repeated scenario in experiment index");
            rows.append("<tr data-scenario=\"").append(name).append("\"><td>").append(role(state))
                    .append("<br><small>seed ").append(state.seed()).append(" · ").append(state.condition())
                    .append(" · память ").append(state.memoryEnabled() ? "включена" : "выключена")
                    .append("<br>Добыча: ").append(state.foragingPolicy()).append("</small></td>");
            cell(rows, "еда " + initial.ledger().initialFood() + ", вода " + initial.ledger().initialWater());
            cell(rows, alive(initial) + " → " + alive(state) + " / " + state.residents().size());
            cell(rows, Long.toString(state.tick()));
            cell(rows, state.metrics().gifts() + " / " + state.metrics().refusals() + " / " + state.metrics().trades());
            rows.append("<td>").append(link(name + "-initial.json", "Начало t=0")).append("<br>")
                    .append(link(name + "-checkpoint.json", "Дисковый checkpoint t=" + state.tick() / 2)).append("<br>")
                    .append(link(name + "-final.json", "Итог t=" + state.tick())).append("</td></tr>\n");

            var events = state.events();
            int from = Math.max(0, events.size() - MAX_PREVIEW_EVENTS);
            long total = state.nextEventId() - 1;
            previews.append("<details class=\"case\" data-scenario=\"").append(name).append("\" data-total-events=\"")
                    .append(total).append("\" data-preview-events=\"").append(events.size() - from).append("\"><summary>")
                    .append(role(state)).append(" · seed ").append(state.seed()).append(" · последние ")
                    .append(events.size() - from).append(" из ").append(total).append(" событий</summary>");
            if (from < events.size()) {
                previews.append("<p class=\"muted\">Показаны ID ").append(events.get(from).id()).append("–")
                        .append(events.getLast().id()).append(". Полный испущенный поток этого сценария находится в events.csv.</p>")
                        .append("<div class=\"scroll\"><table><thead><tr><th>ID / шаг</th><th>Событие</th><th>Участники</th><th>Еда / вода</th></tr></thead><tbody>");
                for (var event : events.subList(from, events.size())) {
                    previews.append("<tr data-event-id=\"").append(event.id()).append("\"><td>").append(event.id())
                            .append(" / ").append(event.tick()).append("</td>");
                    cell(previews, kind(event.kind()));
                    cell(previews, "#" + event.actor() + (event.target() < 0 ? "" : " → #" + event.target()));
                    cell(previews, event.food() + " / " + event.water());
                    previews.append("</tr>");
                }
                previews.append("</tbody></table></div>");
            } else previews.append("<p>Движок ещё не испустил событий в этом сценарии.</p>");
            previews.append("</details>\n");
        }
        return HEADER + """
                <h1>Десять незнакомцев</h1>
                <p>Локальный опыт по явным правилам. Здесь показаны настоящие сохранения и события headless-движка.
                Это не видео Minecraft, не работа LLM и не доказательство человеческого поведения.</p>
                <nav><a href="initial-observer.html">Посмотреть начало</a><a href="observer.html">Посмотреть итог и решения</a>
                <a href="events.csv">Полный поток событий CSV</a><a href="manifest.properties">Условия и проверки</a></nav>
                <section><h2>Что задано в начале</h2>
                <p>В каждом случае 10 взрослых, пустые личные инвентари, память и сведения об участках; нейтральные связи
                и две оценки с нулевым опытом. Враги, друзья, лидеры и профессии не назначены.
                Добытое переносится в личных инвентарях; обязательного общего склада нет.</p>
                <p>Мир — сетка 16 × 16 без препятствий, четыре конечных участка еды и четыре воды.
                Начальный ресурс указан ниже; координаты зависят от seed. Календарь, рождения и возобновление выключены.</p>
                <p>Условия не являются «отсутствием правил»: потребности, доступные действия, локальное восприятие,
                правила обмена и обновления оценок заданы разработчиком. Начальные JSON записаны до первого шага,
                прочитаны обратно и сравнены с исходным состоянием. Это наблюдение старта, а не реконструкция из итога.</p>
                </section><section><h2>Основной опыт и контроли</h2>
                <p>Memory-off — отдельный контроль: он отключает накопление социального опыта, сохраняя текущее восприятие и личную карту ресурсов.
                Не смешивайте эти случаи с основным baseline. Выживание означает лишь наличие живых к указанному шагу.</p>
                <div class="scroll"><table><thead><tr><th>Сценарий</th><th>Начальный запас</th><th>Живы: начало → итог / зарегистрированы</th>
                <th>Шаг</th><th>Подарки / отказы / бартер</th><th>Исходные JSON</th></tr></thead><tbody>
                """ + rows + """
                </tbody></table></div></section><section><h2>Что действительно произошло</h2>
                <p>Это объективный журнал наблюдателя. Он не становится знаниями жителей.
                Ниже только последние события каждого случая; все испущенные события с непрерывными ID сохранены в CSV.
                Каждое движение, отдых и каждое решение не являются отдельным событием этого журнала.</p>
                """ + previews + """
                </section><section><h2>Как читать наблюдения</h2>
                <p>Начало и итог находятся на отдельных страницах. В них можно выбрать жителя, его личную карту либо объективную карту наблюдателя.
                Это два сохранённых момента, а не покадровое воспроизведение пути. Решение означает выбранную попытку, не гарантированный успех.</p>
                """ + "<p>Личная память хранит не более " + PersonalMemory.CAPACITY + " записей, история решений — " + DecisionTrace.CAPACITY
                + ". Радиус личного обзора ресурсов — " + SocialSimulation.VISION_RADIUS + ", взаимодействия — " + SocialSimulation.INTERACTION_RADIUS
                + ". Старые записи могут быть вытеснены; полный поток событий отдельно сохранён в events.csv.</p>"
                + """
                <p>Непрерывный прогон сравнивается с веткой из начального файла: она доходит до середины,
                сохраняет и загружает checkpoint, затем получает точно тот же полный итог. Проверка не придумывает прошлое
                и не добавляет события повторной ветки в основной CSV.</p>
                <p>Страница не устанавливает, что память улучшила выживание или что возникли социальные институты.
                Сравнивайте отдельные условия и наблюдаемый результат. Для длинного опыта нужны новые проверки.</p></section>
                </main></body></html>
                """;
    }

    private static String name(SocialState state) {
        return "seed-" + state.seed() + "-" + state.condition().name().toLowerCase(Locale.ROOT)
                + "-memory-" + (state.memoryEnabled() ? "on" : "off");
    }

    private static String role(SocialState state) {
        if (state.condition() == SocialState.Condition.ABUNDANT)
            return state.memoryEnabled() ? "Основной baseline" : "Контроль социальной памяти";
        return state.memoryEnabled() ? "Стресс ограниченных ресурсов" : "Стресс + контроль памяти";
    }

    private static long alive(SocialState state) {
        return state.residents().stream().filter(SocialState.Resident::alive).count();
    }

    private static String kind(PersonalMemory.Kind kind) {
        return switch (kind) {
            case GATHER -> "Добыча";
            case CONSUME -> "Потребление";
            case REQUEST -> "Просьба";
            case GIFT -> "Передача в подарок";
            case TRADE -> "Обмен";
            case REFUSAL -> "Отказ";
            case PRESSURED_TRANSFER -> "Передача под давлением";
            default -> kind.name();
        };
    }

    private static void cell(StringBuilder html, String text) { html.append("<td>").append(escape(text)).append("</td>"); }
    private static String link(String href, String label) { return "<a href=\"" + escape(href) + "\">" + escape(label) + "</a>"; }
    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static final String HEADER = """
            <!doctype html><html lang="ru"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; connect-src 'none'; base-uri 'none'; form-action 'none'">
            <title>Genesis — начало, события и итог опыта</title>
            <style>body{margin:0;background:#111918;color:#edf4ee;font:16px/1.6 system-ui,sans-serif}main{max-width:1280px;margin:auto;padding:32px 24px}
            h1{font-size:34px}h2{font-size:22px}a{color:#b7e2ca}nav{display:flex;flex-wrap:wrap;gap:16px;padding:18px 0}section{background:#1a2523;border:1px solid #33433f;border-radius:12px;padding:22px;margin:20px 0}
            table{border-collapse:collapse;width:100%}th,td{text-align:left;padding:10px;border-bottom:1px solid #3b4d46;vertical-align:top}small,.muted{color:#b5c7bc}.scroll{overflow:auto}.case{padding:12px 0;border-bottom:1px solid #3b4d46}.case summary{cursor:pointer;font-weight:600}</style></head><body><main>
            """;
}
