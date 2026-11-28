package validation

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import moe.tlaster.iroh.IrohAndroid
import org.junit.Test

class AndroidExchangeTest {
    @Test fun authenticatedRoundTrip() = runBlocking {
        IrohAndroid.initialize(InstrumentationRegistry.getInstrumentation().targetContext)
        exchange()
    }
}
