package io.vertx.grpc.server.impl;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.base64.Base64;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.internal.buffer.BufferInternal;
import io.vertx.grpc.common.InvalidMessagePayloadException;
import io.vertx.grpc.common.WireFormat;
import io.vertx.grpc.common.impl.GrpcMessageDeframer;
import io.vertx.grpc.common.impl.Http2GrpcMessageDeframer;

/**
 * Deframes a {@code application/grpc-web-text} request body.
 *
 * <p>A grpc-web-text body is a binary gRPC-Web body encoded in base64: the same sequence of length-prefixed frames
 * ({@code [flag: 1 byte][length: 4 bytes][message]}), as text. This deframer only undoes the base64 and hands the
 * decoded bytes to an {@link Http2GrpcMessageDeframer}, which splits them into messages exactly as it does for a
 * binary body. A body can therefore carry any number of messages, over any HTTP version, and messages are delivered
 * as soon as they are decoded instead of when the body ends.</p>
 *
 * <p>Three properties of the base64 text shape the decoding:</p>
 * <ul>
 *   <li>The text may contain whitespace, e.g. line breaks, anywhere. It carries no data and is dropped before
 *   anything else, so that the points below only deal with base64 characters.</li>
 *   <li>Base64 encodes 3 bytes as 4 characters, and the body arrives in chunks of arbitrary size. Only whole groups
 *   of 4 characters are decoded; a chunk's trailing 1 to 3 characters are kept until the next chunk completes them.</li>
 *   <li>A sender may encode the body piece by piece (e.g. one message at a time) and concatenate the results. Each
 *   piece then ends with its own {@code =} padding, so padding can appear in the middle of the body:
 *   {@code AAAAAAUKA2Zvbw==AAAAAAgKBmJhcmJheg==}. Netty's decoder, like most base64 decoders, stops at the first
 *   padding, so the text is split after each run of {@code =} and each piece is decoded on its own.</li>
 * </ul>
 */
class TextMessageDeframer implements GrpcMessageDeframer {

  private final Http2GrpcMessageDeframer deframer;

  private Buffer pending = BufferInternal.buffer();
  private InvalidMessagePayloadException failure;

  TextMessageDeframer(String encoding, WireFormat format) {
    this.deframer = new Http2GrpcMessageDeframer(encoding, format);
  }

  @Override
  public void maxMessageSize(long maxMessageSize) {
    deframer.maxMessageSize(maxMessageSize);
  }

  @Override
  public void update(Buffer chunk) {
    if (pending != null) {
      appendBase64(chunk);
      // Decode the longest prefix made of whole 4 character groups (length rounded down to a multiple of 4)
      decode(pending.length() & ~3);
    }
  }

  @Override
  public void end() {
    if (pending != null) {
      // No more text will come: decode what is left, the sender may have omitted the final padding
      decode(pending.length());
    }
    deframer.end();
  }

  /**
   * Append the base64 characters of {@code chunk} to {@link #pending}, skipping whitespace.
   */
  private void appendBase64(Buffer chunk) {
    int len = chunk.length();
    int start = 0;
    for (int idx = 0; idx < len; idx++) {
      byte c = chunk.getByte(idx);
      if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
        if (idx > start) {
          pending.appendBuffer(chunk, start, idx - start);
        }
        start = idx + 1;
      }
    }
    if (start < len) {
      pending.appendBuffer(chunk, start, len - start);
    }
  }

  /**
   * Decode the first {@code len} characters of {@link #pending} into the binary deframer and keep the rest.
   */
  private void decode(int len) {
    ByteBuf text = ((BufferInternal) pending).getByteBuf();
    int from = 0;
    while (from < len) {
      // A piece ends after its padding, or at len when the text has no more padding
      int to = text.indexOf(from, len, (byte) '=');
      if (to < 0) {
        to = len;
      }
      while (to < len && text.getByte(to) == '=') {
        to++;
      }
      try {
        deframer.update(BufferInternal.buffer(Base64.decode(text, from, to - from)));
      } catch (IllegalArgumentException e) {
        // Not base64: report it once from next() and ignore the rest of the body
        failure = new InvalidMessagePayloadException(null, e);
        pending = null;
        return;
      }
      from = to;
    }
    pending = pending.getBuffer(len, pending.length());
  }

  @Override
  public Object next() {
    if (failure != null) {
      Object ret = failure;
      failure = null;
      return ret;
    }
    // After a failure, messages already decoded are dropped: the call is cancelled anyway
    return pending == null ? null : deframer.next();
  }
}
