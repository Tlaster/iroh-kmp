package validation

import kotlin.test.Test
import kotlinx.coroutines.runBlocking

class ExchangeTest {
    @Test fun authenticatedRoundTrip() = runBlocking { exchange() }
}
