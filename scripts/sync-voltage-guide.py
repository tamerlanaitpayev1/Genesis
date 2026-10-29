"""Write Genesis-owned voltage help and diagnostics; existing translations are retained."""
import json
from pathlib import Path

root = Path(__file__).resolve().parents[1]
labels = {
    "gui.genesis.machine.voltage.items": ("Предметы", "Items"),
    "gui.genesis.machine.voltage.network": ("Электросеть", "Power network"),
    "gui.genesis.machine.voltage.device_items": ("Предметы устройства", "Device inventory"),
    "gui.genesis.machine.voltage.tier.low": ("НН (%s)", "LV (%s)"),
    "gui.genesis.machine.voltage.tier.medium": ("СН (%s)", "MV (%s)"),
    "gui.genesis.machine.voltage.tier.high": ("ВН (%s)", "HV (%s)"),
    "gui.genesis.machine.voltage.input": ("Вход сзади: %s", "Rear input: %s"),
    "gui.genesis.machine.voltage.output": ("Выход спереди: %s", "Front output: %s"),
    "gui.genesis.machine.voltage.conversion": (
        "%s → %s энергии · Потери 2%% · Пауза ≥ %s тиков",
        "%s → %s energy · 2%% loss · Cooldown ≥ %s ticks"),
    "gui.genesis.machine.voltage.buffer": ("Выходной буфер: %s / %s", "Output buffer: %s / %s"),
    "gui.genesis.machine.voltage.cable_class": ("Класс соединений: %s", "Connection class: %s"),
    "gui.genesis.machine.voltage.cable_faces": (
        "Все шесть граней соединяют только свой класс. Кабель не хранит энергию. Разные классы соединяются через трансформатор.",
        "All six faces connect the same class only. Cables store no energy. Different classes need a transformer."),
    "gui.genesis.machine.voltage.no_recipe": (
        "Предметы не нужны для передачи энергии. Рецепт выбирать не требуется.",
        "Power transfer needs no items or recipe selection."),
    "gui.genesis.machine.voltage.network_hint": (
        "Для быстрого переноса и содержимого устройства нажмите «Предметы».",
        "Open Items for the device inventory, Shift transfer and stack collection."),
    "gui.genesis.machine.voltage.items_hint": (
        "Все 27 ячеек устройства доступны. Вернуться к показаниям: «Электросеть».",
        "All 27 device slots are available. Power network returns to the readings."),
    "gui.genesis.machine.status.voltage_mismatch": ("Несовместимое напряжение: питание отключено", "Voltage mismatch: power blocked"),
    "gui.genesis.machine.status.voltage_network": ("Сеть напряжения готова", "Voltage network ready"),
    "gui.genesis.machine.status.transformer_buffer_full": ("Нет места для новой порции энергии", "No room for the next energy batch"),
    "gui.genesis.machine.status.transformer_cooling": ("Интервал преобразования", "Conversion cooldown"),
    "gui.genesis.machine.status.transformer_input_missing": ("Нет входной сети сзади трансформатора", "No input network behind transformer"),
    "gui.genesis.machine.status.transformer_ready": ("Готов зарядить выходной буфер", "Ready to charge the output buffer"),
    "genesis.guide.page.voltage.title": ("Напряжения и трансформаторы", "Voltages and transformers"),
    "genesis.guide.page.voltage.1": (
        "1. Прежние генераторы, опоры и станки работают в НН (32). Новые кабели СН (128) и ВН (512) образуют отдельные сети. Число обозначает игровой класс напряжения, а не расход рецепта.",
        "1. Existing generators, poles and machines use LV (32). New MV (128) and HV (512) cables form separate networks. These are game voltage classes, not recipe costs."),
    "genesis.guide.page.voltage.2": (
        "2. У трансформатора вход сзади, выход спереди — со стороны белой стрелки. Боковые грани не соединяют сети. Выбирай нужное направление: НН → СН, СН → НН, СН → ВН или ВН → СН. Между трансформаторами поставь кабель соответствующего класса.",
        "2. Input is at the rear, output at the white front arrow. Side faces do not connect networks. Choose LV → MV, MV → LV, MV → HV or HV → MV. Place a cable of the matching class between transformers."),
    "genesis.guide.page.voltage.3": (
        "3. Нижняя пара передаёт 1000 → 980 энергии, верхняя — 4000 → 3920. Минимальная пауза — 20 тиков. Потери 2% оплачиваются каждый раз, в том числе при обратном преобразовании. Буфер хранит до 128 000; полный выход ждёт потребителя.",
        "3. The lower pair converts 1000 → 980 energy; the upper pair converts 4000 → 3920. Minimum cooldown: 20 ticks. Each conversion loses 2%, including reverse conversion. A 128,000 buffer waits when there is insufficient room."),
    "genesis.guide.page.voltage.4": (
        "4. Не подключай СН/ВН прямо к старому станку или опоре: несовместимая сеть отключает питание без взрыва. Исправь проводку — работа возобновится. Редстоун останавливает зарядку и выдачу трансформатора. Схема: генератор → НН/СН → кабель СН → СН/НН → станок.",
        "4. Do not connect MV/HV directly to an existing machine or pole: mismatched networks block power without explosions. Correct the wiring to resume. Redstone stops transformer charging and output. Example: generator → LV/MV → MV cable → MV/LV → machine."),
}
for language, index in (("ru_ru", 0), ("en_us", 1)):
    path = root / "minecraft-mod/src/main/resources/assets/genesis/lang" / (language + ".json")
    data = json.loads(path.read_text(encoding="utf-8-sig"))
    data.update({key: text[index] for key, text in labels.items()})
    path.write_text(json.dumps(data, ensure_ascii=False, indent=4) + "\n", encoding="utf-8")
print(f"Updated {len(labels)} voltage labels in each language.")
