"""Update Genesis-owned material guide text; no external files or downloads."""
import json
from pathlib import Path

root = Path(__file__).resolve().parents[1]
metals = {"iron": ("железа", "iron"), "copper": ("меди", "copper"),
          "gold": ("золота", "gold"), "tin": ("олова", "tin"), "lead": ("свинца", "lead")}
names = {
    "item.genesis.powered_tool.charge": ("Заряд: %s / %s", "Charge: %s / %s"),
    "item.genesis.powered_tool.hint": ("%s энергии за блок; железный уровень. Зарядка: зарядник оборудования.", "%s energy per block; iron tier. Recharge in an equipment charger."),
    "item.genesis.powered_tool.invalid": ("Повреждены данные заряда — работа остановлена", "Invalid charge data — tool stopped"),
    "block.genesis.tin_ore": ("Оловянная руда", "Tin Ore"),
    "block.genesis.deepslate_tin_ore": ("Глубинная оловянная руда", "Deepslate Tin Ore"),
    "block.genesis.lead_ore": ("Свинцовая руда", "Lead Ore"),
    "block.genesis.deepslate_lead_ore": ("Глубинная свинцовая руда", "Deepslate Lead Ore"),
    "item.genesis.raw_tin": ("Необработанное олово", "Raw Tin"),
    "item.genesis.raw_lead": ("Необработанный свинец", "Raw Lead"),
    "genesis.guide.page.materials.title": ("Руды и обработка материалов", "Ores and material processing"),
    "genesis.guide.page.materials.1": (
        "1. Олово (Y 0–64) и свинец (Y −48–24) появляются в новых участках обычного мира. Олову нужна каменная кирка, свинцу — железная. Добывают их также фабричные буры.",
        "1. Tin (Y 0–64) and lead (Y −48–24) generate in new Overworld chunks. Tin needs a stone pick; lead needs iron. Factory drills can mine both."),
    "genesis.guide.page.materials.2": (
        "2. Дробилка превращает сырой металл в две дроблёные фракции. Их можно плавить сразу или промыть за 100 воды каждую: промывка даёт концентрат и малую порцию пыли. Девять малых порций прессуются в одну пыль.",
        "2. Crush raw metal into two crushed portions. Smelt directly or wash each with 100 water for concentrate and tiny dust. Compress nine tiny dusts into one dust."),
    "genesis.guide.page.materials.3": (
        "3. Термосепаратор превращает концентрат в пыль для печи. Подключи питание; промывке подай воду трубой или ведром в сырьё. ПКМ → «Выбрать рецепт». Свободное место нужно для всех продуктов, включая пустое ведро.",
        "3. The thermal separator prepares concentrate for smelting. Connect power and feed the washer water through a pipe or input bucket. Right-click → Select recipe. Leave room for every output, including the empty bucket."),
    "genesis.guide.page.materials.4": (
        "4. Сплавочная печь делает бронзу; формовщик — пластины, провод и корпуса. Экстрактор перерабатывает соты в игровую резину, уголь — в волокно для углеродных пластин. Утилизатор принимает только указанные в рецепте металлические изделия.",
        "4. Alloy copper and tin into bronze. Form plates, wire and casings. Extract fictional rubber from honeycomb and carbon fibre from coal, then form and compress carbon plates. Recycling accepts only the listed metal products."),
    "genesis.guide.page.electric_tools.title": ("Ручные электрические инструменты", "Handheld electric tools"),
    "genesis.guide.page.electric_tools.1": (
        "1. Ручной электробур и электропила — отдельные инструменты. Их рецепты используют корпуса, изолированный провод, двигатель и батарею; бур также требует бронзу, пила — углеродные пластины.",
        "1. The powered drill and chainsaw use a casing, insulated wire, motor and battery. The drill also needs bronze; the saw needs carbon plates."),
    "genesis.guide.page.electric_tools.2": (
        "2. Новый инструмент разряжен. Подключи зарядник оборудования к фабричному питанию и положи инструмент в его вход. Зарядка расходует энергию сети; забери инструмент из выхода.",
        "2. A new tool is empty. Connect an equipment charger to factory power and place the tool in its input. Charging spends network energy; collect the tool from the output."),
    "genesis.guide.page.electric_tools.3": (
        "3. Ёмкость — 10 000, расход — 100 за разрушенный блок. Бур работает как железная кирка, пила — как железный топор. Разряженный инструмент не добывает блоки; защищённые блоки остаются защищёнными.",
        "3. Capacity is 10,000; a broken block costs 100. The drill has iron-pick capabilities, the saw iron-axe capabilities. An empty tool cannot mine; protected blocks stay protected."),
    "genesis.guide.page.electric_tools.4": (
        "4. Это инструменты игрока: жители пока не выбирают и не заряжают их самостоятельно. Заряд сохраняется в предмете; выбрасывание и повторное поднятие не заряжают его.",
        "4. These are player tools; residents do not yet choose or charge them autonomously. Charge is stored in the item; dropping and picking it up does not refill it."),
}
operations = {
    "crush_raw_": ("Дробление сырого металла: ", "Crush raw "),
    "grind_": ("Измельчение слитка: ", "Grind ingot: "),
    "wash_": ("Промывка: ", "Wash "),
    "separate_": ("Термообработка концентрата: ", "Separate concentrate: "),
    "smelt_crushed_": ("Плавка дроблёной фракции: ", "Smelt crushed "),
    "smelt_": ("Плавка пыли: ", "Smelt dust: "),
    "compact_tiny_": ("Прессование малых порций: ", "Compact tiny dust: "),
}
for metal, translations in metals.items():
    for prefix, labels in operations.items():
        suffix = "_ingot" if prefix == "grind_" else "_dust" if prefix in ("smelt_", "compact_tiny_") else ""
        names["recipe.genesis." + prefix + metal + suffix] = tuple(labels[i] + translations[i] for i in range(2))
for lang, index in (("ru_ru", 0), ("en_us", 1)):
    path = root / "minecraft-mod/src/main/resources/assets/genesis/lang" / (lang + ".json")
    data = json.loads(path.read_text(encoding="utf-8-sig"))
    data.update({key: value[index] for key, value in names.items()})
    path.write_text(json.dumps(data, ensure_ascii=False, indent=4) + "\n", encoding="utf-8")
print(f"Updated {len(names)} material guide and recipe labels in each language.")
