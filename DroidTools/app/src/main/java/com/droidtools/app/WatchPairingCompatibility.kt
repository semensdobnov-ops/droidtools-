package com.droidtools.app

/**
 * Read-only compatibility assessment for first-time Apple Watch pairing.
 *
 * The assessment distinguishes published support from unverified alternatives.
 * It deliberately does not invoke exploits, install tweaks, or write to an iPhone.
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
    private const val MIN_PAIRBACK_IOS = "17.0"
    private const val MAX_PAIRBACK_IOS = "18.7.1"
    private const val BOOKRESTORE_PATCHED_FROM = "18.7.5"

    fun assess(productType: String?, iosVersion: String?): Assessment {
        val primary = when {
            iosVersion.isNullOrBlank() -> Assessment(
                Status.IOS_VERSION_UNKNOWN,
                "Версия iOS не определена. Подключи iPhone и обнови сведения устройства.",
                productType,
                iosVersion
            )

            productType != null && productType != EXPECTED_PRODUCT_TYPE -> Assessment(
                Status.UNSUPPORTED_DEVICE,
                "Обнаружена модель $productType. Этот профиль рассчитан на iPhone SE (2020), iPhone12,8.",
                productType,
                iosVersion
            )

            productType == null -> Assessment(
                Status.DEVICE_UNKNOWN,
                "Модель iPhone не определена. Подключи устройство по USB и обнови сведения.",
                null,
                iosVersion
            )

            isWithinPairBackRange(iosVersion) -> Assessment(
                Status.READY_FOR_EXPERIMENTAL_REVIEW,
                "iPhone SE (2020) · iOS $iosVersion попадает в опубликованный диапазон PairBack. Это только предварительный допуск к изучению метода, а не гарантия сопряжения.",
                productType,
                iosVersion
            )

            else -> Assessment(
                Status.UNSUPPORTED_IOS_VERSION,
                "iOS $iosVersion находится за пределами опубликованного диапазона PairBack ($MIN_PAIRBACK_IOS–$MAX_PAIRBACK_IOS). Это не означает, что все альтернативы исключены.",
                productType,
                iosVersion
            )
        }

        return primary.copy(
            summary = primary.summary + alternativeRoutesSummary(productType, iosVersion)
        )
    }

    private fun alternativeRoutesSummary(productType: String?, iosVersion: String?): String {
        val parsed = iosVersion?.let(::parseVersion)
        val pairBackSupported = parsed != null &&
            compareVersions(parsed, parseVersion(MIN_PAIRBACK_IOS)!!) >= 0 &&
            compareVersions(parsed, parseVersion(MAX_PAIRBACK_IOS)!!) <= 0
        val bookRestorePatched = parsed != null &&
            compareVersions(parsed, parseVersion(BOOKRESTORE_PATCHED_FROM)!!) >= 0

        return buildString {
            append("\n\nПроверка возможных способов:")
            append("\n1. PairBack: ")
            append(
                if (pairBackSupported) {
                    "версия iOS в заявленном диапазоне $MIN_PAIRBACK_IOS–$MAX_PAIRBACK_IOS; конкретное сочетание iPhone/Watch всё равно требует отдельной проверки."
                } else {
                    "не подходит для этой версии iOS: опубликованный верхний предел — $MAX_PAIRBACK_IOS. DarkSword не запускается."
                }
            )

            append("\n2. Nugget / BookRestore: ")
            append(
                when {
                    iosVersion.isNullOrBlank() ->
                        "нужна точная версия iOS; применение не выполняется."
                    bookRestorePatched ->
                        "на iOS $iosVersion механизм BookRestore закрыт начиная с $BOOKRESTORE_PATCHED_FROM; запись NanoRegistry через этот путь не предлагается."
                    else ->
                        "потенциальный путь изменения флагов, но поддержка именно этого сочетания watchOS и iPhone не доказана; автоматическое применение отключено."
                }
            )

            append("\n3. watched (jailbreak-tweak): ")
            append(
                if (productType == EXPECTED_PRODUCT_TYPE) {
                    "требует jailbreak на самом iPhone. Для iPhone SE (2020) + iOS $iosVersion + watchOS 26 подтверждённого успешного теста не найдено."
                } else {
                    "требует jailbreak на самом iPhone и отдельной проверки модели; совместимость с watchOS 26 не подтверждена."
                }
            )

            append("\n4. Штатный способ Apple: iOS 18.7.8 не соответствует требованию iOS 26 для официального обновления до watchOS 26 на поддерживаемом iPhone.")

            append("\n\nИтог: это диагностическая оценка, а не реальная попытка Bluetooth-сопряжения. DroidTools не изменяет MobileGestalt/NanoRegistry, не устанавливает tweak, не запускает эксплойт и не сбрасывает PairRecord.")
        }
    }

    private fun isWithinPairBackRange(value: String): Boolean {
        val parsed = parseVersion(value) ?: return false
        val min = parseVersion(MIN_PAIRBACK_IOS)!!
        val max = parseVersion(MAX_PAIRBACK_IOS)!!
        return compareVersions(parsed, min) >= 0 && compareVersions(parsed, max) <= 0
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
