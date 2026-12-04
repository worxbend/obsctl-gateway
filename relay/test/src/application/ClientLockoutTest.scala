package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.protocol.obs.ObsCloseCode
import com.worxbend.obsctl.relay.domain.LockoutPolicy
import java.time.Duration
import wvlet.uni.test.*

class ClientLockoutTest extends UniTest:
  private val AuthenticationFailed = ObsCloseCode.AuthenticationFailed.code
  private val DecodeError          = ObsCloseCode.MessageDecodeError.code
  private val Caller               = "198.51.100.11"
  private val Other                = "198.51.100.12"

  private def policy(failures: Int, windowS: Int, durationS: Int): LockoutPolicy =
    LockoutPolicy(
      failures = failures,
      window   = Duration.ofSeconds(windowS),
      duration = Duration.ofSeconds(durationS),
    )

  private def record(lockout: ClientLockout, caller: String, atNanos: Long, policy: LockoutPolicy, code: Int): Unit =
    lockout.record(caller = caller, code = code, nowNanos = atNanos, policy = policy)

  test("five closes with 4009 within the window lock that address for the duration, and no other address") {
    val chosen  = policy(failures = 5, windowS = 60, durationS = 60)
    val lockout = ClientLockout()
    val start   = 1_000_000_000_000L
    val fifth   = start + 4
    (0 until 4).foreach { offset =>
      record(lockout = lockout, caller = Caller, atNanos = start + offset, policy = chosen, code = AuthenticationFailed)
    }
    lockout.isLocked(caller = Caller, nowNanos = start + 3) shouldBe false
    record(lockout = lockout, caller = Caller, atNanos = fifth, policy = chosen, code = AuthenticationFailed)
    lockout.isLocked(caller = Caller, nowNanos = fifth) shouldBe true
    lockout.isLocked(caller = Other, nowNanos = fifth) shouldBe false
    val until = fifth + chosen.duration.toNanos
    lockout.isLocked(caller = Caller, nowNanos = until - 1) shouldBe true
    lockout.isLocked(caller = Caller, nowNanos = until) shouldBe false
  }

  test("a close other than 4009 does not count") {
    val chosen  = policy(failures = 5, windowS = 60, durationS = 60)
    val lockout = ClientLockout()
    val start   = 1_000_000_000_000L
    (0 until 5).foreach { offset =>
      record(lockout = lockout, caller = Caller, atNanos = start + offset, policy = chosen, code = DecodeError)
    }
    lockout.isLocked(caller = Caller, nowNanos = start + 4) shouldBe false
  }

  test("a failure older than the window does not count, and one exactly at the window does") {
    val chosen    = policy(failures = 2, windowS = 60, durationS = 60)
    val lockout   = ClientLockout()
    val start     = 1_000_000_000_000L
    record(lockout = lockout, caller = Caller, atNanos = start, policy   = chosen, code = AuthenticationFailed)
    val outside   = start + chosen.window.toNanos + 1
    record(lockout = lockout, caller = Caller, atNanos = outside, policy = chosen, code = AuthenticationFailed)
    lockout.isLocked(caller = Caller, nowNanos = outside) shouldBe false

    val fresh   = ClientLockout()
    val onEdge  = start + chosen.window.toNanos
    record(lockout = fresh, caller = Caller, atNanos = start, policy  = chosen, code = AuthenticationFailed)
    record(lockout = fresh, caller = Caller, atNanos = onEdge, policy = chosen, code = AuthenticationFailed)
    fresh.isLocked(caller = Caller, nowNanos = onEdge) shouldBe true
  }

  test("a further 4009 while locked starts the duration again from that close") {
    val chosen  = policy(failures = 5, windowS = 60, durationS = 60)
    val lockout = ClientLockout()
    val start   = 1_000_000_000_000L
    (0 until 5).foreach { offset =>
      record(lockout = lockout, caller = Caller, atNanos = start + offset, policy = chosen, code = AuthenticationFailed)
    }
    val again = start + 10_000_000_000L
    record(lockout = lockout, caller = Caller, atNanos = again, policy = chosen, code = AuthenticationFailed)
    val until = again + chosen.duration.toNanos
    lockout.isLocked(caller = Caller, nowNanos = until - 1) shouldBe true
    lockout.isLocked(caller = Caller, nowNanos = until) shouldBe false
  }

  test("a close that no longer meets the threshold does not clear a lock that has not expired") {
    val chosen      = policy(failures = 2, windowS = 10, durationS = 30)
    val lockout     = ClientLockout()
    val start       = 1_000_000_000_000L
    record(lockout = lockout, caller = Caller, atNanos = start, policy     = chosen, code = AuthenticationFailed)
    record(lockout = lockout, caller = Caller, atNanos = start + 1, policy = chosen, code = AuthenticationFailed)
    // Both earlier closes must sit past the window. `start + window` still counts the close at `start + 1`.
    val later = start + 1 + chosen.window.toNanos + 1
    record(lockout = lockout, caller = Caller, atNanos = later, policy = chosen, code = AuthenticationFailed)
    val until = start + 1 + chosen.duration.toNanos
    lockout.isLocked(caller = Caller, nowNanos = later) shouldBe true
    lockout.isLocked(caller = Caller, nowNanos = until - 1) shouldBe true
    lockout.isLocked(caller = Caller, nowNanos = until) shouldBe false
  }
