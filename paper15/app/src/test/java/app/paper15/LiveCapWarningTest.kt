package app.paper15

import app.paper15.core.AutoConfig
import app.paper15.core.CC_PER_DOLLAR
import app.paper15.core.SizeMode
import app.paper15.ui.screens.liveCapWarning
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LiveCapWarningTest {
    @Test fun `warns only when the auto size is bigger than the live cap`() {
        val cap = 10 * CC_PER_DOLLAR
        assertNotNull(liveCapWarning(AutoConfig(sizeMode = SizeMode.DOLLARS, sizeDollarsCc = 50 * CC_PER_DOLLAR), cap))
        assertNull(liveCapWarning(AutoConfig(sizeMode = SizeMode.DOLLARS, sizeDollarsCc = 10 * CC_PER_DOLLAR), cap))
        // 10 contracts at 90%: $9 + fees fits in $10; 20 do not.
        assertNull(liveCapWarning(AutoConfig(sizeMode = SizeMode.CONTRACTS, sizeContracts = 10, oddsMax = 900), cap))
        assertNotNull(liveCapWarning(AutoConfig(sizeMode = SizeMode.CONTRACTS, sizeContracts = 20, oddsMax = 900), cap))
    }
}
