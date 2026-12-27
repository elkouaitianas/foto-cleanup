package it.rekeep.app.categories

import it.rekeep.app.media.MediaSignals
import java.text.Normalizer

/** Nothing here is a proof: files can be renamed, moved, or saved by another app. */
enum class Evidence {
    /** The folder or the app that saved the item. */
    PROBABLE,

    /** Only the file name, which stays when a file is copied or shared. To be shown as uncertain. */
    UNCERTAIN,

    /** The signals are known and none matches. */
    NONE,

    /** The folder or the name is missing, and what is left does not match. */
    UNKNOWN,
}

internal fun MediaSignals.screenshot(): Evidence = when {
    folders().any { it in SCREENSHOT_FOLDERS } -> Evidence.PROBABLE
    name != null && SCREENSHOT_NAMES.any(name.replaceFirst(COPY_OF, "").simplified()::startsWith) -> Evidence.UNCERTAIN
    else -> withoutMatch()
}

internal fun MediaSignals.whatsApp(): Evidence = when {
    owner in WHATSAPP_PACKAGES || folders().any(::isWhatsAppFolder) -> Evidence.PROBABLE
    name != null && WHATSAPP_NAMES.any { it.containsMatchIn(name) } -> Evidence.UNCERTAIN
    else -> withoutMatch()
}

private fun MediaSignals.withoutMatch() =
    if (folder == null || name == null) Evidence.UNKNOWN else Evidence.NONE

private fun MediaSignals.folders(): List<String> =
    folder.orEmpty().split('/').filter { it.isNotBlank() }.map { it.simplified() }

private fun isWhatsAppFolder(folder: String) =
    folder in WHATSAPP_FOLDERS || WHATSAPP_MEDIA_FOLDER.matches(folder)

/** Lower case, without accents, and without the separators that phones write differently. */
private fun String.simplified(): String =
    Normalizer.normalize(this, Normalizer.Form.NFKD).lowercase()
        .filter { it.isLetterOrDigit() || it == '.' }

private val WHATSAPP_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")
private val WHATSAPP_FOLDERS = WHATSAPP_PACKAGES + setOf("whatsapp", "whatsappbusiness")

/** "WhatsApp Images", "WhatsApp Business Video", also with a translated last word. */
private val WHATSAPP_MEDIA_FOLDER = Regex("whatsapp(business)?(images?|videos?|animatedgifs|documents|immagini|bilder|imagenes|imagens|fotos?)")

/** Names given by the phone and by WhatsApp Web, also translated or after "Copy of". */
private val WHATSAPP_NAMES = listOf(
    // IMG-20260102-WA0003.jpg
    Regex("(^|[^A-Za-z0-9])(IMG|VID|GIF)-\\d{8}-WA\\d{4,}", RegexOption.IGNORE_CASE),
    // WhatsApp Image 2026-01-02 at 10.11.12.jpeg, Immagine WhatsApp 2026-01-02 ore 10.11.12.jpeg
    Regex("(^|[^A-Za-z0-9])WhatsApp[^A-Za-z0-9].*\\d{4}-\\d{2}-\\d{2}", RegexOption.IGNORE_CASE),
)

/** "Copy of", as file managers write it before the name. */
private val COPY_OF = Regex("^(copy of|copia di|copia de|copie de|cópia de|kopie von) ", RegexOption.IGNORE_CASE)

/** Compared after [simplified]. Phones translate these names, so an unlisted language gives no match. */
private val SCREENSHOT_NAMES = listOf(
    "Screenshot", "Screen Shot", "Schermata", "Istantanea schermo", "Capture d’écran", "Captura de pantalla",
    "Captura de tela", "Captura de ecrã", "Bildschirmfoto", "Schermafbeelding", "Skärmbild", "Skærmbillede",
    "Skjermbilde", "Zrzut ekranu", "Ekran görüntüsü", "Снимок экрана", "Скриншот", "لقطة شاشة",
    "スクリーンショット", "스크린샷", "截屏", "截图", "屏幕截图", "截圖", "螢幕截圖",
).map { it.simplified() }

private val SCREENSHOT_FOLDERS = SCREENSHOT_NAMES.toSet() + listOf(
    "Screenshots", "Screen Shots", "Schermate", "Istantanee schermo", "Captures d’écran", "Capturas de pantalla",
    "Capturas de tela", "Capturas de ecrã", "Bildschirmfotos", "Schermafbeeldingen", "Skärmbilder",
    "Skærmbilleder", "Skjermbilder", "Zrzuty ekranu", "Ekran görüntüleri", "Снимки экрана", "Скриншоты",
    "لقطات الشاشة",
).map { it.simplified() }
