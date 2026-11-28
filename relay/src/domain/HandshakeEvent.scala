package com.worxbend.obsctl.relay.domain

/** What can happen to one client session; `ClientHandshake.on` decides what follows. */
enum HandshakeEvent:
  case Received(frame: String)
  case ReceivedBinary

  /** The Identify timeout of SPEC 4.2 rule 4 ran out; T2.2 runs the timer. */
  case IdentifyTimeout

  /** The upstream OBS session identified with this version. */
  case UpstreamReady(negotiatedRpcVersion: Int)

  /** The upstream OBS session could not be opened (SPEC 4.2 rule 9). */
  case OpenFailed

  /** A frame from OBS. */
  case UpstreamFrame(frame: String)

  /** The upstream closed, with the code its close frame carried or the one Uni reports for a lost connection. */
  case UpstreamClosed(code: Int, reason: String)

  /** The owner has carried out a `Release`: the frames held since then are asked for. */
  case Released

  /** The client's socket closed, by either side. */
  case Disconnected
