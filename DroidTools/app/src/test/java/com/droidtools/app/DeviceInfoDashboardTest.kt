package com.droidtools.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceInfoDashboardTest {
    @Test
    fun groupsDeviceFieldsAndHidesUnavailableValues() {
        val report = """
            Модель: iPhone SE (2-го поколения) (iPhone12,8)
            Имя устройства: Test iPhone
            iOS: 18.7.8
            Сборка iOS: 22H
            Серийный номер: ABC123
            IMEI: 123456789012345
            ЦВЕТ И КОРПУС
            Передняя сторона (DeviceColor): Не получен
            Корпус (DeviceEnclosureColor): Чёрный
            АККУМУЛЯТОР
            Заряд: 82%
            Состояние / максимальная ёмкость АКБ: 86%
            Количество циклов: Не предоставлено
            ПАМЯТЬ
            Общий объём данных: 64.0 ГБ
            Доступно данных: 28.0 ГБ
            АКТИВАЦИЯ И БЕЗОПАСНОСТЬ
            Активация: Активировано
            FMI / Activation Lock: Не проверено — iOS не предоставила достоверное значение
        """.trimIndent()

        val dashboard = DeviceInfoDashboard.parse(report)
        val titles = dashboard.sections.map { it.title }
        val allEntries = dashboard.sections.flatMap { it.entries }

        assertEquals(
            listOf("Основное", "Идентификаторы", "Внешний вид", "Аккумулятор", "Память", "Безопасность"),
            titles
        )
        assertEquals(12, dashboard.fieldCount)
        assertTrue(allEntries.any { it.label == "Серийный номер" && it.value == "ABC123" })
        assertTrue(allEntries.any { it.label == "Заряд" && it.value == "82%" })
        assertFalse(allEntries.any { it.label == "Передняя сторона (DeviceColor)" })
        assertFalse(allEntries.any { it.label == "FMI / Activation Lock" })
        assertTrue(dashboard.toPlainText().contains("Доступно данных"))
    }

    @Test
    fun placesNewBatterySimAndImeisInCorrectSections() {
        val dashboard = DeviceInfoDashboard.parse(
            """
                IMEI 3: 123450987654321
                Напряжение аккумулятора: 3850
                Температура аккумулятора: 28
                Серийный номер аккумулятора: BAT123
                Дата изготовления аккумулятора: 2024-01
                Версия настроек оператора: 60.0
                Пакет оператора: com.example.carrier
                Состояние SIM: Ready
                Состояние лотка SIM: Present
            """.trimIndent()
        )
        val bySection = dashboard.sections.associate { it.title to it.entries.map { entry -> entry.label } }
        assertTrue(bySection["Идентификаторы"].orEmpty().contains("IMEI 3"))
        assertTrue(bySection["Аккумулятор"].orEmpty().contains("Температура аккумулятора"))
        assertTrue(bySection["Аккумулятор"].orEmpty().contains("Дата изготовления аккумулятора"))
        assertTrue(bySection["Связь"].orEmpty().contains("Состояние SIM"))
        assertTrue(bySection["Связь"].orEmpty().contains("Пакет оператора"))
        assertEquals(9, dashboard.fieldCount)
    }

    @Test
    fun keepsFalseValuesAndLegitimateInactiveActivationState() {
        val dashboard = DeviceInfoDashboard.parse(
            """
                Защита паролем: Нет
                Активация: Не активировано
            """.trimIndent()
        )
        val entries = dashboard.sections.flatMap { it.entries }
        assertEquals(2, dashboard.fieldCount)
        assertTrue(entries.any { it.label == "Защита паролем" && it.value == "Нет" })
        assertTrue(entries.any { it.label == "Активация" && it.value == "Не активировано" })
    }
}
