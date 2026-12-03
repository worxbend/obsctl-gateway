package com.worxbend.obsctl.agent.application

import wvlet.uni.control.{ResultClass, Retry}

/** Capped exponential backoff with full jitter, for the relay and for OBS (SPEC 4.7). */
final case class ReconnectSchedule(initialMillis: Int, capMillis: Int, multiplier: Double)

object ReconnectSchedule:
  /** The running agent: a fifth of a second, doubling, never past five seconds. */
  val Steady: ReconnectSchedule = ReconnectSchedule(initialMillis = 200, capMillis = 5000, multiplier = 2.0)

  /** Tests. Short enough that recovery fits the suite without `OBSCTL_SLOW`. */
  val Prompt: ReconnectSchedule = ReconnectSchedule(initialMillis = 20, capMillis = 40, multiplier = 2.0)

  /** `withJitter` keeps the previous wait base, so the copy plants `initialMillis` before the first sleep. */
  def attempts(schedule: ReconnectSchedule): Retry.RetryContext =
    val initial = schedule.initialMillis
    Retry
      .withJitter(
        maxRetry              = Int.MaxValue,
        initialIntervalMillis = initial,
        maxIntervalMillis     = schedule.capMillis,
        multiplier            = schedule.multiplier,
      )
      .noRetryLogging
      .withErrorClassifier(classify)
      .copy(baseWaitMillis = initial, nextWaitMillis = initial)

  private def classify(error: Throwable): ResultClass.Failed = error match
    case lost: Lost => Retry.retryableFailure(lost)
    case other      => Retry.nonRetryableFailure(other)

  /** The peer is still gone. The wait, then another attempt. */
  final class Lost extends RuntimeException

  /** Shutdown asked the loop to finish. */
  final class Stopped extends RuntimeException
