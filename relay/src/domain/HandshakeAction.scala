package com.worxbend.obsctl.relay.domain

/** What a step of `ClientHandshake` asks its owner to do, in order. */
enum HandshakeAction:
  /** A frame of the relay's own to the client: Hello or Identified. */
  case Send(frame: String)

  /** Open the upstream OBS session for this client. */
  case Open(client: IdentifiedClient)

  /** A client frame after Identified, passed on unchanged (SPEC 4.2 rule 6). */
  case Forward(frame: String)

  /** A frame from OBS, passed to the client unchanged (SPEC 4.2 rule 6). */
  case Deliver(frame: String)

  /** Report `Released` once the actions before this one are done, to fetch the OBS frames that arrived meanwhile. */
  case Release

  case Close(error: HandshakeError)

  /** Close the client with the code the upstream closed with (SPEC 4.2 rule 8). */
  case CloseWith(code: Int, reason: String)

  /** End the upstream session, because the client is gone or was closed. */
  case EndUpstream
