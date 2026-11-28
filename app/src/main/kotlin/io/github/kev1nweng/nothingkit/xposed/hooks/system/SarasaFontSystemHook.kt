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
    private val SANS_SERIF = Regex("""<family name="sans-serif">[\s\S]*?</family>""")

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
        val origin = File(ORIGIN_XML).readText()
        if (!SANS_SERIF.containsMatchIn(origin)) {
            ctx.logError("No sans-serif family in $ORIGIN_XML")
            return
        }
        // Font paths are fontDir ("/system/fonts/") + file name.
        val family = buildString {
            append("<family name=\"sans-serif\">\n")
            for ((stem, weight, italic) in present) {
                append("    <font weight=\"$weight\" style=\"${if (italic) "italic" else "normal"}\">")
                append("../..${SarasaFont.DIR}/$stem.ttf</font>\n")
            }
            append("  </family>")
        }
        val generated = File(GENERATED_XML)
        generated.writeText(SANS_SERIF.replaceFirst(origin, Regex.escapeReplacement(family)))

        val parse = ctx.findClass("android.graphics.fonts.SystemFonts").declaredMethods
            .single { it.name == "getSystemFontConfigInternal" && it.parameterCount == 7 }
        ctx.module.hook(parse).intercept { chain ->
            if (chain.getArg(0) != ORIGIN_XML) return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            args[0] = GENERATED_XML
            chain.proceed(args)
        }
        ctx.log("Sarasa Gothic SC is sans-serif (${present.size} files)")
    }
}
