package moe.tlaster.iroh.internal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class FutureCancellationTest {
    @Test fun releasesFutureWhenCallerIsAlreadyCancelled() = runBlocking {
        var freed = 0
        launch {
            cancel()
            uniffiRustCallAsync(
                rustFuture = 42L,
                pollFunc = { _, _, _ -> error("Cancelled future was polled") },
                completeFunc = { _, _ -> Unit },
                freeFunc = { handle -> assertEquals(42L, handle); freed++ },
                cancelFunc = {},
                liftFunc = {},
                errorHandler = UniffiNullRustCallStatusErrorHandler,
            )
        }.join()
        assertEquals(1, freed)
    }
}
