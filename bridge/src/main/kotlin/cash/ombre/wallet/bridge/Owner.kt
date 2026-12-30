// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.bridge

import cash.ombre.wallet.core.Outcome
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Ends a job with a problem that has a name. Like [Refusal], it never leaves this module. */
internal class ProblemException(val problem: WalletProblem) : Exception(problem.toString())

/** Makes values of the exceptions of this module. */
internal inline fun <T> attempt(what: () -> T): Outcome<T, WalletProblem> = try {
    Outcome.Ok(what())
} catch (e: ProblemException) {
    Outcome.Bad(e.problem)
} catch (e: Refusal) {
    Outcome.Bad(WalletProblem.Other(e.message))
} catch (_: RejectedExecutionException) {   // from Owner
    Outcome.Bad(WalletProblem.Closed)
}

/**
 * The one thread that uses a wallet, from opening it to closing it. The library is not made for more than one.
 *
 * Reading many blocks can take minutes. So a refresh makes way for everything else: whoever waits for his turn
 * interrupts it, and it goes on afterwards.
 */
internal class Owner(private val calls: Calls, private val atTheEnd: () -> Unit) {
    private val jobs = Executors.newSingleThreadExecutor { job ->
        Thread(null, job, "wallet", STACK_SIZE).also {
            it.isDaemon = true
            thread = it
        }
    }

    @Volatile
    private var thread: Thread? = null

    /** For [calls] that other threads make while this one is busy. The wallet must not be closed in the meantime. */
    private val lock = Any()
    private var wallet = 0L

    /** Ends the connection to the node, for a refresh that waits for an answer. */
    @Volatile
    var cut: () -> Unit = {}

    @Volatile
    private var isRefreshing = false

    @Volatile
    private var isInterrupted = false

    /** Does [job] when its turn has come, and waits for it. RejectedExecutionException: [end] was there before. */
    fun <T> run(job: () -> T): T {
        val begin = System.nanoTime()
        return await(job) {
            if (isRefreshing) {
                isInterrupted = true
                synchronized(lock) { if (wallet != 0L) calls.stop(wallet) }
                if (System.nanoTime() - begin > PATIENCE_NANOS) cut()
            }
        }
    }

    /** Like [run], but others can interrupt it. Null if that has happened: then it has to go on later. */
    fun <T> refresh(job: () -> T): T? = await({
        isInterrupted = false
        isRefreshing = true
        val result = try {
            job()
        } catch (e: Exception) {
            if (!isInterrupted) throw e
            null
        } finally {
            isRefreshing = false
        }
        if (isInterrupted) null else result
    }) { }

    /** Until [job] has ended, [remind] runs every now and then: a refresh that has just begun does not hear it yet. */
    private inline fun <T> await(noinline job: () -> T, remind: () -> Unit): T {
        check(Thread.currentThread() !== thread) { "a job of the wallet cannot wait for another one" }
        val result = FutureTask(job)
        jobs.execute(result)
        while (true) {
            remind()
            try {
                return result.get(PAUSE_MILLIS, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                continue
            } catch (e: ExecutionException) {
                throw e.cause!!
            }
        }
    }

    /** The last block that a refresh has read; 0 if there was none yet. */
    fun height(): Long = synchronized(lock) { if (wallet == 0L) 0 else calls.height(wallet) }

    /** The thread ends after the jobs that it has already, and takes no others. */
    fun end() {
        jobs.shutdown()
        atTheEnd()
    }

    // ---- For jobs only: in the wallet's thread

    /** Takes the wallet that [function] opens. */
    fun open(function: Function, request: Request) = take(calls.call(function, 0, request) { number() })

    /** Calls a function that needs no wallet. */
    fun <T> callWithout(function: Function, request: Request, read: Answer.() -> T): T =
        calls.call(function, 0, request, read)

    fun <T> call(function: Function, request: Request = Request(), read: Answer.() -> T): T {
        if (wallet == 0L) throw ProblemException(WalletProblem.Closed)   // a refresh that closing has interrupted
        return calls.call(function, wallet, request, read)
    }

    /** If the library cannot save the wallet, it stays open. */
    fun close(save: Boolean) {
        val closing = wallet
        if (closing == 0L) return
        take(0)
        try {
            calls.call(Function.CLOSE, closing, Request().flag(save)) { }
        } catch (e: Refusal) {
            take(closing)
            throw e
        }
    }

    private fun take(wallet: Long) = synchronized(lock) { this.wallet = wallet }

    private companion object {
        /** The library puts some megabytes on the stack when it makes a key of a password. */
        const val STACK_SIZE = 8L shl 20
        const val PAUSE_MILLIS = 50L

        /** A refresh has this time to end by itself, which spares it a new connection to the node. */
        const val PATIENCE_NANOS = 1_000_000_000L
    }
}
