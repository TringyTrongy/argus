package dev.sago.app.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class FormulasTest {

    @Test fun latexOnScreen() {
        // What Gemma wrote on the phone.
        assertEquals("The chemical formula for nitrogen dioxide is NO₂.", Formulas.forDisplay("The chemical formula for nitrogen dioxide is \$\\text{NO}_2\$."))
        assertEquals("Area is π r².",Formulas.forDisplay("Area is \$\\pi r^2\$."))
        assertEquals("It is 3/4 of 8.", Formulas.forDisplay("It is \$\\frac{3}{4}\$ of 8."))
        assertEquals("Water is 100°C at sea level.", Formulas.forDisplay("Water is 100\$^\\circ\$C at sea level."))
    }

    @Test fun plainFormulasOnScreen() {
        assertEquals("Glucose is C₆H₁₂O₆ and water H₂O.", Formulas.forDisplay("Glucose is C6H12O6 and water H2O."))
        // Not formulas: currency, models, vitamins, acronyms.
        assertEquals("It costs \$100 and the B12 dose is in the US.", Formulas.forDisplay("It costs \$100 and the B12 dose is in the US."))
        assertEquals("COVID19 and A320", Formulas.forDisplay("COVID19 and A320"))
        assertEquals("between \$100 and \$200", Formulas.forDisplay("between \$100 and \$200"))
    }

    @Test fun formulasSpoken() {
        assertEquals("The chemical formula for nitrogen dioxide is N O 2.", Formulas.forSpeech("The chemical formula for nitrogen dioxide is \$\\text{NO}_2\$."))
        assertEquals("Glucose is C 6 H 12 O 6.", Formulas.forSpeech("Glucose is C6H12O6."))
        assertEquals("The area is pi r squared.", Formulas.forSpeech("The area is \$\\pi r^2\$."))
        assertEquals("It boils at 100 degrees Celsius.", Formulas.forSpeech("It boils at 100°C."))
        assertEquals("x equals 3 plus or minus 2.", Formulas.forSpeech("x equals 3 ± 2."))
        assertEquals("square root of 9 is 3.", Formulas.forSpeech("√9 is 3."))
    }

    @Test fun ordinaryTextUntouched() {
        val s = "The Chief Minister of Tamil Nadu is C. Joseph Vijay, since 10 May 2026."
        assertEquals(s, Formulas.forDisplay(s))
        assertEquals(s, Formulas.forSpeech(s))
    }
}
