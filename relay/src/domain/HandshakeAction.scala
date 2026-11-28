package com.worxbend.obsctl.relay.domain

/** What a step of `ClientHandshake` asks its owner to do, in order. */
enum HandshakeAction:
  /** A frame of the relay's own to the client: Hello or Identified. */
  case Send(frame: String)

  /** Open the upstream OBS session for this client. */
  case Open(client: IdentifiedClient)

  /** A client frame after Identified, passed on unchanged (SPEC 4.2 rule 6). */
  case Forward(frame: String)

  case Close(error: HandshakeError)

  /** End the upstream session, because the client is gone or was closed. */
  case EndUpstream
