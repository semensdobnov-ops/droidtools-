package com.droidtools.app

/**
 * Read-only compatibility assessment for first-time Apple Watch pairing.
 * This deliberately does not invoke exploits or write to an iPhone.
 */
internal object WatchPairingCompatibility {
    enum class Status {
        READY_FOR_EXPERIMENTAL_REVIEW,
        UNSUPPORTED_IOS_VERSION,
        UNSUPPORTED_DEVICE,
        DEVICE_UNKNOWN,
        IOS_VERSION_UNKNOWN
    }

    data class Assessment(
        val status: Status,
        val summary: String,
        val detectedProductType: String?,
        val detectedIosVersion: String?
    )

    private const val EXPECTED_PRODUCT_TYPE = "iPhone12,8" // iPhone SE (2020)
    private const val MIN_IOS = "18.0"
    private const val MAX_TESTED_IOS = "18.7.1"

    fun assess(productType: String?, iosVersion: String?): Assessment {
        if (iosVersion.isNullOrBlank()) {
            return Assessment(
                Status.IOS_VERSION_UNKNOWN,
                "Версия iOS не определена. Подключи iPhone и обнови сведения устройства. Никаких изменений не выполнено.",
                productType,
                iosVersion
            )
        }

        if (productType != null && productType != EXPECTED_PRODUCT_TYPE) {
            return Assessment(
                Status.UNSUPPORTED_DEVICE,
                "Обнаружена модель $productType. Этот профиль проверки рассчитан на iPhone SE (2020), iPhone12,8. Применение заблокировано.",
                productType,
                iosVersion
            )
        }

        if (productType == null) {
            return Assessment(
                Status.DEVICE_UNKNOWN,
                "Модель iPhone не определена. Подключи устройство по USB и обнови сведения. Применение заблокировано.",
                null,
                iosVersion
            )
        }

        val parsed = parseVersion(iosVersion)
        val min = parseVersion(MIN_IOS)!!
        val max = parseVersion(MAX_TESTED_IOS)!!
        if (parsed == null || compareVersions(parsed, min) < 0 || compareVersions(parsed, max) > 0) {
            return Assessment(
                Status.UNSUPPORTED_IOS_VERSION,
                "iOS $iosVersion находится вне заявленного диапазона PairBack 0.1.3 (iOS 18.0–18.7.1). Для iOS 18.7.8 метод не подтверждён; запуск эксплойта и запись системных файлов отключены.",
                productType,
                iosVersion
            )
        }

        return Assessment(
            Status.READY_FOR_EXPERIMENTAL_REVIEW,
            "iPhone SE (2020) · iOS $iosVersion попадает в заявленный диапазон PairBack. Это не подтверждает совместимость конкретной модели и не разрешает применение. Сначала требуется отдельная проверка отката и безопасности.",
            productType,
            iosVersion
        )
    }

    private fun parseVersion(value: String): List<Int>? {
        val match = Regex("^\\s*(\\d+(?:\\.\\d+){1,3})(?:[-+].*)?\\s*$").matchEntire(value)
            ?: return null
        return match.groupValues[1].split(".").map { it.toIntOrNull() ?: return null }
    }

    private fun compareVersions(left: List<Int>, right: List<Int>): Int {
        val count = maxOf(left.size, right.size)
        for (index in 0 until count) {
            val a = left.getOrElse(index) { 0 }
            val b = right.getOrElse(index) { 0 }
            if (a != b) return a.compareTo(b)
        }
        return 0
    }
}
