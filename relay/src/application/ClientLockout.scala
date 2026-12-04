package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.protocol.obs.ObsCloseCode
import com.worxbend.obsctl.relay.domain.LockoutPolicy
import java.util.concurrent.atomic.AtomicReference
import scala.annotation.tailrec

/** After `policy.failures` closes with 4009 from one address within `policy.window`, client upgrades from that address
  * are refused until `policy.duration` after the close that crossed the threshold (SPEC 5). A later 4009 while the
  * lock still holds starts that duration again, from that close. Other close codes are ignored. One instance serves
  * both client doors; the agent routes never call it.
  */
final class ClientLockout:
  private val records = AtomicReference(Map.empty[String, ClientLockout.Record])

  def isLocked(caller: String, nowNanos: Long): Boolean =
    records.get().get(caller).exists(_.lockedUntilNanos > nowNanos)

  def record(caller: String, code: Int, nowNanos: Long, policy: LockoutPolicy): Unit =
    if code == ObsCloseCode.AuthenticationFailed.code then note(caller = caller, nowNanos = nowNanos, policy = policy)

  @tailrec
  private def note(caller: String, nowNanos: Long, policy: LockoutPolicy): Unit =
    val before = records.get()
    val next   = ClientLockout.updated(records = before, caller = caller, nowNanos = nowNanos, policy = policy)
    if !records.compareAndSet(before, next) then note(caller = caller, nowNanos = nowNanos, policy = policy)

object ClientLockout:
  private val Empty = Record(failuresAtNanos = Vector.empty, lockedUntilNanos = 0L)

  final private case class Record(failuresAtNanos: Vector[Long], lockedUntilNanos: Long)

  private def updated(
    records:  Map[String, Record],
    caller:   String,
    nowNanos: Long,
    policy:   LockoutPolicy,
  ): Map[String, Record] =
    val advanced = advance(
      record   = records.getOrElse(caller, Empty),
      nowNanos = nowNanos,
      policy   = policy,
    )
    records.updated(caller, advanced).filter { (address, record) =>
      address == caller || record.lockedUntilNanos > nowNanos || record.failuresAtNanos.exists(at =>
        inWindow(at = at, nowNanos = nowNanos, policy = policy)
      )
    }

  private def advance(record: Record, nowNanos: Long, policy: LockoutPolicy): Record =
    val recent =
      record.failuresAtNanos.filter(at => inWindow(at = at, nowNanos = nowNanos, policy = policy)) :+ nowNanos
    val refreshed =
      if recent.size >= policy.failures then nowNanos + policy.duration.toNanos else 0L
    // A close too old to meet the threshold on its own must not clear a lock that has not expired.
    Record(failuresAtNanos = recent, lockedUntilNanos = record.lockedUntilNanos.max(refreshed))

  private def inWindow(at: Long, nowNanos: Long, policy: LockoutPolicy): Boolean =
    val elapsed = nowNanos - at
    elapsed >= 0 && elapsed <= policy.window.toNanos
