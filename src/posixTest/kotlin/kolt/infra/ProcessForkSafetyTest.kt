package kolt.infra

import kotlin.concurrent.AtomicInt
import kotlin.native.concurrent.FutureState
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import platform.posix.usleep

@OptIn(ObsoleteWorkersApi::class, NativeRuntimeApi::class)
class ProcessForkSafetyTest {

  // A forked child that runs Kotlin code before exec blocks forever when the
  // fork lands inside a collection: the GC thread that would release it does
  // not exist in the child. A regression leaves the hung child behind.
  @Test
  fun executeCommandDoesNotHangWhenForkingDuringGarbageCollection() {
    val stop = AtomicInt(0)
    val churns = List(CHURN_THREADS) { Worker.start() }
    val spawner = Worker.start()
    churns.forEachIndexed { i, churn ->
      churn.execute(TransferMode.SAFE, { Pair(stop, i) }) { (flag, index) ->
        var sink = 0
        var round = 0
        while (flag.value == 0) {
          val garbage = List(2_000) { "s$it-$round".repeat(4) }
          sink += garbage.size
          round++
          if (index == 0 && round % 20 == 0) GC.collect()
        }
        sink
      }
    }
    val succeeded = AtomicInt(0)
    val spawned =
      spawner.execute(TransferMode.SAFE, { succeeded }) { count ->
        repeat(SPAWNS) {
          if (executeCommand(listOf("true") + List(32) { "arg$it" }, PROBE_ENV).isOk) {
            count.incrementAndGet()
          }
        }
      }

    var waitedMs = 0
    while (spawned.state != FutureState.COMPUTED && waitedMs < DEADLINE_MS) {
      usleep(50_000u)
      waitedMs += 50
    }
    stop.value = 1
    if (spawned.state != FutureState.COMPUTED) {
      fail("a child hung before exec after ${succeeded.value} of $SPAWNS spawns")
    }
    assertEquals(SPAWNS, succeeded.value)
    churns.forEach { it.requestTermination().result }
    spawner.requestTermination().result
  }

  private companion object {
    const val SPAWNS = 1_000
    const val CHURN_THREADS = 3
    val PROBE_ENV = (1..16).associate { "KOLT_FORK_PROBE_$it" to "value-$it" }
    const val DEADLINE_MS = 60_000
  }
}
