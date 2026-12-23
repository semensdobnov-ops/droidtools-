package com.droidtools.app

/**
 * Converts the verbose Lockdown report into a small, human-readable device dashboard.
 * Unknown and unavailable fields are deliberately hidden rather than presented as
 * misleading values or raw protocol output.
 */
internal object DeviceInfoDashboard {
    data class Entry(val label: String, val value: String)
    data class Section(val title: String, val entries: List<Entry>)
    data class Dashboard(val sections: List<Section>) {
        val fieldCount: Int get() = sections.sumOf { it.entries.size }

        fun toPlainText(): String = buildString {
            sections.forEachIndexed { index, section ->
                if (index > 0) append('\n')
                append(section.title).append('\n')
                section.entries.forEach { entry ->
                    append(entry.label).append(": ").append(entry.value).append('\n')
                }
            }
        }.trim()
    }

    private val sectionOrder = listOf(
        "Основное", "Идентификаторы", "Внешний вид", "Аккумулятор",
        "Связь", "Память", "Безопасность", "Подключение", "Дополнительно"
    )

    private val headings = mapOf(
        "ЦВЕТ И КОРПУС" to "Внешний вид",
        "АККУМУЛЯТОР" to "Аккумулятор",
        "СЕТЬ И МОДЕМ" to "Связь",
        "ПАМЯТЬ" to "Память",
        "АКТИВАЦИЯ И БЕЗОПАСНОСТЬ" to "Безопасность",
        "СОСТОЯНИЕ ДОСТУПА" to "Подключение"
    )

    private val sectionByLabel = mapOf(
        "Модель" to "Основное",
        "Имя устройства" to "Основное",
        "iOS" to "Основное",
        "Сборка iOS" to "Основное",
        "Класс устройства" to "Основное",
        "Аппаратная модель" to "Основное",
        "Аппаратная платформа" to "Основное",
        "Номер модели корпуса (Axxxx)" to "Основное",
        "Артикул / номер из Lockdown (ModelNumber)" to "Основное",
        "Внутренний идентификатор Apple" to "Основное",
        "Региональная версия" to "Основное",
        "Архитектура CPU" to "Дополнительно",
        "Board ID" to "Дополнительно",
        "Chip ID" to "Дополнительно",
        "Unique Chip ID" to "Дополнительно",
        "Серийный номер" to "Идентификаторы",
        "IMEI" to "Идентификаторы",
        "IMEI 2" to "Идентификаторы",
        "IMEI 3" to "Идентификаторы",
        "MEID" to "Идентификаторы",
        "UDID" to "Идентификаторы",
        "Передняя сторона (DeviceColor)" to "Внешний вид",
        "Корпус (DeviceEnclosureColor)" to "Внешний вид",
        "RGB-код устройства (DeviceRGBColor)" to "Внешний вид",
        "RGB корпуса" to "Внешний вид",
        "Цвет задней панели (DeviceBackingColor)" to "Внешний вид",
        "Цвет стекла (DeviceCoverGlassColor)" to "Внешний вид",
        "Цвет корпуса (DeviceHousingColor)" to "Внешний вид",
        "Материал корпуса" to "Внешний вид",
        "Материал заднего стекла" to "Внешний вид",
        "Материал переднего стекла" to "Внешний вид",
        "Необработанный цвет корпуса" to "Дополнительно",
        "Политика цветового профиля" to "Дополнительно",
        "Заряд" to "Аккумулятор",
        "Заряжается" to "Аккумулятор",
        "Состояние / максимальная ёмкость АКБ" to "Аккумулятор",
        "Количество циклов" to "Аккумулятор",
        "Расчётная ёмкость" to "Аккумулятор",
        "Напряжение аккумулятора" to "Аккумулятор",
        "Температура аккумулятора" to "Аккумулятор",
        "Серийный номер аккумулятора" to "Аккумулятор",
        "Дата изготовления аккумулятора" to "Аккумулятор",
        "Максимальная ёмкость (сырое значение)" to "Дополнительно",
        "Версия модема" to "Связь",
        "Серийный номер модема" to "Связь",
        "Wi‑Fi MAC" to "Связь",
        "Bluetooth MAC" to "Связь",
        "Ethernet MAC" to "Связь",
        "Поддержка сотовой связи" to "Связь",
        "Версия настроек оператора" to "Связь",
        "Пакет оператора" to "Связь",
        "Состояние SIM" to "Связь",
        "Состояние лотка SIM" to "Связь",
        "Общий объём данных" to "Память",
        "Доступно данных" to "Память",
        "Активация" to "Безопасность",
        "FMI / Activation Lock" to "Безопасность",
        "Защита паролем" to "Безопасность",
        "Сопряжение" to "Подключение",
        "Lockdown-сессия" to "Подключение",
        "Защищённый канал" to "Подключение",
        "Дополнительные индивидуальные запросы" to "Подключение"
    )

    private val unavailableMarkers = listOf(
        "не получено", "не предоставлено", "не предоставлен",
        "не получен", "не проверено", "не определено", "не определён",
        "недоступен", "недоступно", "not available", "n/a"
    )

    fun parse(report: String): Dashboard {
        val buckets = linkedMapOf<String, LinkedHashMap<String, Entry>>()
        report.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEach
            val heading = headings[line.uppercase()]
            if (heading != null) return@forEach
            val separator = line.indexOf(':')
            if (separator <= 0) return@forEach
            val label = line.substring(0, separator).trim()
            val value = line.substring(separator + 1).trim()
            if (label.isEmpty() || value.isEmpty() || isUnavailable(value)) return@forEach

            val section = sectionByLabel[label] ?: "Дополнительно"
            val entries = buckets.getOrPut(section) { linkedMapOf() }
            entries[label] = Entry(label, value)
        }

        val sections = sectionOrder.mapNotNull { title ->
            buckets[title]?.values?.toList()?.takeIf { it.isNotEmpty() }?.let {
                Section(title, it)
            }
        }
        return Dashboard(sections)
    }

    private fun isUnavailable(value: String): Boolean {
        val normalized = value.trim().lowercase()
        return normalized == "—" || normalized == "-" ||
            unavailableMarkers.any(normalized::contains)
    }
}
