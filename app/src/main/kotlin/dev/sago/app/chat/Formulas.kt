package dev.sago.app.chat

/**
 * Formulas as a person reads and says them. Asked for the formula of nitrogen dioxide, Gemma wrote
 * "$\text{NO}_2$": the screen showed the LaTeX and the voice read out dollars and backslashes.
 * [forDisplay] turns LaTeX and plain chemical formulas into readable text (NO₂, x², a/b);
 * [forSpeech] goes on to spell them for the synthesiser ("N O 2", "x squared").
 */
object Formulas {

    private const val SUB = "₀₁₂₃₄₅₆₇₈₉"
    private const val SUP = "⁰¹²³⁴⁵⁶⁷⁸⁹"

    /** Every element symbol, for telling NO2 or C6H12O6 from words and model numbers. */
    private val ELEMENTS = (
        "H He Li Be B C N O F Ne Na Mg Al Si P S Cl Ar K Ca Sc Ti V Cr Mn Fe Co Ni Cu Zn Ga Ge As Se Br Kr Rb Sr Y Zr " +
            "Nb Mo Tc Ru Rh Pd Ag Cd In Sn Sb Te I Xe Cs Ba La Ce Pr Nd Pm Sm Eu Gd Tb Dy Ho Er Tm Yb Lu Hf Ta W Re Os Ir " +
            "Pt Au Hg Tl Pb Bi Po At Rn Fr Ra Ac Th Pa U Np Pu Am Cm Bk Cf Es Fm Md No Lr Rf Db Sg Bh Hs Mt Ds Rg Cn Nh Fl Mc Lv Ts Og"
        ).split(' ').toSet()

    private val SYMBOLS = mapOf(
        "times" to "×", "cdot" to "·", "pm" to "±", "approx" to "≈", "le" to "≤", "leq" to "≤", "ge" to "≥", "geq" to "≥",
        "neq" to "≠", "ne" to "≠", "rightarrow" to "→", "to" to "→", "longrightarrow" to "→", "rightleftharpoons" to "⇌",
        "leftrightarrow" to "↔", "infty" to "∞", "degree" to "°", "circ" to "°", "div" to "÷", "partial" to "∂",
        "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ", "Delta" to "Δ", "theta" to "θ", "lambda" to "λ",
        "mu" to "μ", "pi" to "π", "sigma" to "σ", "Sigma" to "Σ", "omega" to "ω", "Omega" to "Ω", "rho" to "ρ", "epsilon" to "ε",
    )

    private val MATH = Regex("""\$\$(.+?)\$\$|\$([^$\n]+?)\$|\\\((.+?)\\\)|\\\[(.+?)\\]""", RegexOption.DOT_MATCHES_ALL)
    private val WRAPPED = Regex("""\\(?:text|mathrm|mathbf|textbf|mathit|operatorname|ce)\{([^{}]*)\}""")
    private val FRAC = Regex("""\\[dt]?frac\{([^{}]*)\}\{([^{}]*)\}""")
    private val SQRT = Regex("""\\sqrt\{([^{}]*)\}""")
    private val COMMAND = Regex("""\\([A-Za-z]+)""")
    private val SUB_SCRIPT = Regex("""_\{?(\d+)\}?""")
    private val SUP_SCRIPT = Regex("""\^\{?(\d+)\}?""")
    private val SUP_CIRC = Regex("""\^\{?\\circ\}?""")
    private val FORMULA = Regex("""(?<![A-Za-z0-9])(?:[A-Z][a-z]?[0-9₀-₉]*)+(?![A-Za-z0-9₀-₉])""")
    private val SEGMENT = Regex("""([A-Z][a-z]?)([0-9₀-₉]*)""")

    /** Readable on screen: LaTeX gone, chemical formulas and powers with sub- and superscripts. */
    fun forDisplay(text: String): String {
        if (text.isEmpty()) return text
        var s = MATH.replace(text) { m ->
            val inner = m.groupValues.drop(1).first { it.isNotEmpty() }
            // "$" alone is money ("between $100 and $200") unless what it wraps looks like LaTeX.
            if (m.value.startsWith("$") && !m.value.startsWith("$$") && inner.none { it in "\\^_{" }) m.value else math(inner)
        }
        // LaTeX without delimiters (a model that forgot them).
        if ('\\' in s) s = math(s)
        return FORMULA.replace(s) { m -> chemical(m.value)?.let { segs -> segs.joinToString("") { (el, n) -> el + n.map { SUB[it - '0'] }.joinToString("") } } ?: m.value }
    }

    /** For the synthesiser: formulas spelt out, symbols as words. */
    fun forSpeech(text: String): String {
        var s = forDisplay(text)
        s = FORMULA.replace(s) { m -> chemical(m.value)?.joinToString(" ") { (el, n) -> if (n.isEmpty()) el else "$el $n" } ?: m.value }
        s = s.replace(Regex("""√\s*\(?([^\s)]+)\)?""")) { "square root of ${it.groupValues[1]}" }
        s = s.replace(Regex("""([⁰-⁹¹²³]+)""")) { m ->
            when (val n = m.value.map { c -> SUP.indexOf(c).takeIf { it >= 0 } ?: when (c) { '¹' -> 1; '²' -> 2; '³' -> 3; else -> 0 } }.joinToString("")) {
                "2" -> " squared"
                "3" -> " cubed"
                else -> " to the power of $n"
            }
        }
        val words = listOf(
            "°C" to " degrees Celsius", "°F" to " degrees Fahrenheit", "°" to " degrees", "×" to " times ", "·" to " times ",
            "÷" to " divided by ", "±" to " plus or minus ", "≈" to " approximately ", "≤" to " less than or equal to ",
            "≥" to " greater than or equal to ", "≠" to " not equal to ", "→" to " gives ", "⇌" to " is in equilibrium with ",
            "↔" to " and ", "∞" to " infinity", "π" to " pi ", "Δ" to " delta ", "^" to " to the power of ",
        )
        for ((symbol, word) in words) s = s.replace(symbol, word)
        return s.replace(Regex("""[ \t]{2,}"""), " ").replace(Regex(""" ([,.;:!?])"""), "$1").trim()
    }

    /** One LaTeX fragment as readable text. */
    private fun math(latex: String): String {
        var s = latex
        repeat(3) { s = WRAPPED.replace(s) { it.groupValues[1] } }
        repeat(2) {
            s = FRAC.replace(s) { "${it.groupValues[1]}/${it.groupValues[2]}" }
            s = SQRT.replace(s) { "√${it.groupValues[1]}" }
        }
        s = SUP_CIRC.replace(s, "°")
        s = SUB_SCRIPT.replace(s) { it.groupValues[1].map { c -> SUB[c - '0'] }.joinToString("") }
        s = SUP_SCRIPT.replace(s) { it.groupValues[1].map { c -> SUP[c - '0'] }.joinToString("") }
        s = COMMAND.replace(s) { SYMBOLS[it.groupValues[1]] ?: it.groupValues[1] }
        return s.replace(Regex("""\\[,;! ]"""), " ").replace("\\%", "%").replace(Regex("""[{}]"""), "").replace(Regex("""\s+"""), " ").trim()
    }

    /** A chemical formula's (element, count) parts, or null for anything else ("COVID19", "B12", "US"). */
    private fun chemical(token: String): List<Pair<String, String>>? {
        val parts = SEGMENT.findAll(token).map { it.groupValues[1] to it.groupValues[2] }.toList()
        if (parts.joinToString("") { it.first + it.second } != token) return null
        if (parts.any { it.first !in ELEMENTS }) return null
        val counts = parts.map { (el, n) -> el to n.map { c -> SUB.indexOf(c).takeIf { it >= 0 }?.let { '0' + it } ?: c }.joinToString("") }
        // A count somewhere, and two parts or more: NO2, H2O, CO2, C6H12O6; not B12, U2, or a word.
        if (counts.none { it.second.isNotEmpty() } || counts.size < 2) return null
        return counts
    }
}
