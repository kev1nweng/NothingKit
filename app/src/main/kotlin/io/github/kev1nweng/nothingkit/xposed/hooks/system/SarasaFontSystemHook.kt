package io.github.kev1nweng.nothingkit.xposed.hooks.system

import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.shared.SarasaFont
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.io.File

/**
 * Makes Sarasa Gothic SC the `sans-serif` family of the font map system_server hands to apps.
 *
 * Nothing's zygote preloads two maps (`font_fallback.xml` = id 1, `ntfonts.xml` = id 2) and apps
 * switch between them on `Configuration.ntFont`. An app bound with id 1 never switches, so it
 * keeps the map it got from system_server (`FontManagerService`, serialized from
 * `SystemFonts.getSystemFontConfigInternal(font_fallback.xml, …)`). When [SarasaFont.PROP] is set
 * at boot, that parse reads a copy of `font_fallback.xml` whose `sans-serif` family is Sarasa.
 * Takes effect after a reboot; switching to id 2 and back without one gives the zygote's Roboto.
 */
object SarasaFontSystemHook : Hook {
    override val feature = Features.SARASA_FONT
    override val targets = setOf(Packages.SYSTEM)

    private const val ORIGIN_XML = "/system/etc/font_fallback.xml"
    private const val GENERATED_XML = "/data/system/nothingkit_sarasa_fonts.xml"
    private const val GENERATED_OEM_XML = "/data/system/nothingkit_sarasa_fonts_customization.xml"

    /** A named `<family>` element; group 1 is its opening tag, group 2 its name. */
    private val FAMILY = Regex("""(<family\b[^>]*\bname="([^"]+)"[^>]*>)[\s\S]*?</family>""")

    /**
     * Families to turn into Sarasa, with the weights they keep (null = every file).
     * Besides sans-serif, Nothing's own UI (SystemUI styles, QS, status bar, Settings) asks for
     * the fixed-weight Geist families by name, which Nothing pins "regardless of the user's
     * default-font choice"; `inter-*-fixed` are aliases of them. `roboto*` and
     * `sans-serif-regular-fixed` name Roboto files directly, and AOSP's Compose UI uses the
     * `google-sans*` families from the OEM customization XML.
     */
    private fun weightsFor(name: String): Set<Int>? = when {
        name == "sans-serif" || name == "roboto" || name == "roboto-flex" -> null
        name.startsWith("google-sans") -> null
        name == "geist-light-fixed" -> setOf(300)
        name == "geist-regular-fixed" || name == "sans-serif-regular-fixed" -> setOf(400)
        else -> emptySet()
    }

    override fun install(ctx: HookContext) {
        val selected = runCatching {
            Class.forName("android.os.SystemProperties")
                .getMethod("get", String::class.java, String::class.java)
                .invoke(null, SarasaFont.PROP, "") as String
        }.getOrDefault("")
        if (selected != SarasaFont.VALUE) {
            ctx.log("Sarasa not selected")
            return
        }
        val present = SarasaFont.FILES.filter { File("${SarasaFont.DIR}/${it.first}.ttf").isFile }
        if (present.none { it.second == 400 && !it.third }) {
            ctx.logError("Sarasa selected but ${SarasaFont.REGULAR} is missing; is ksu-sarasa-font installed?")
            return
        }

        val replaced = mutableListOf<String>()
        fun rewrite(xml: String): String = FAMILY.replace(xml) { m ->
            val name = m.groupValues[2]
            val weights = weightsFor(name)
            if (weights != null && weights.isEmpty()) return@replace m.value
            val files = present.filter { weights == null || (it.second in weights && !it.third) }
            if (files.isEmpty()) return@replace m.value
            replaced += name
            buildString {
                append(m.groupValues[1]).append('\n')
                // Font paths are fontDir ("/system/fonts/") + file name.
                for ((stem, weight, italic) in files) {
                    append("    <font weight=\"$weight\" style=\"${if (italic) "italic" else "normal"}\">")
                    append("../..${SarasaFont.DIR}/$stem.ttf</font>\n")
                }
                append("  </family>")
            }
        }

        File(GENERATED_XML).writeText(rewrite(File(ORIGIN_XML).readText()))
        if ("sans-serif" !in replaced) {
            ctx.logError("No sans-serif family in $ORIGIN_XML")
            return
        }
        // The OEM customization XML (arg 2) is only known once the parse runs.
        val oemGenerated = HashMap<String, String?>()
        fun oemFor(path: String): String? = synchronized(oemGenerated) {
            oemGenerated.getOrPut(path) {
                runCatching {
                    val source = File(path).takeIf { it.isFile } ?: return@runCatching null
                    File(GENERATED_OEM_XML).apply { writeText(rewrite(source.readText())) }.path
                }.onFailure { ctx.logError("Could not rewrite $path", it) }.getOrNull()
            }
        }

        val parse = ctx.findClass("android.graphics.fonts.SystemFonts").declaredMethods
            .single { it.name == "getSystemFontConfigInternal" && it.parameterCount == 7 }
        ctx.module.hook(parse).intercept { chain ->
            if (chain.getArg(0) != ORIGIN_XML) return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            args[0] = GENERATED_XML
            (args[2] as? String)?.let { oem -> oemFor(oem)?.let { args[2] = it } }
            chain.proceed(args)
        }
        ctx.log("Sarasa Gothic SC replaces ${replaced.distinct()} (${present.size} files)")
    }
}
