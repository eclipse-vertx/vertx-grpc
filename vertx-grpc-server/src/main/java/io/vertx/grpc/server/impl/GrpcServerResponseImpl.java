/*
 * Copyright (c) 2011-2024 Contributors to the Eclipse Foundation
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0, or the Apache License, Version 2.0
 * which is available at https://www.apache.org/licenses/LICENSE-2.0.
 *
 * SPDX-License-Identifier: EPL-2.0 OR Apache-2.0
 */
package io.vertx.grpc.server.impl;

import io.vertx.codegen.annotations.Nullable;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.MultiMap;
import io.vertx.core.internal.ContextInternal;
import io.vertx.grpc.common.CodecException;
import io.vertx.grpc.common.GrpcMessage;
import io.vertx.grpc.common.GrpcMessageEncoder;
import io.vertx.grpc.common.GrpcStatus;
import io.vertx.grpc.common.WireFormat;
import io.vertx.grpc.common.impl.DefaultGrpcHeadersFrame;
import io.vertx.grpc.common.impl.DefaultGrpcMessageFrame;
import io.vertx.grpc.common.impl.DefaultGrpcTrailersFrame;
import io.vertx.grpc.common.impl.GrpcOutboundStream;
import io.vertx.grpc.common.impl.GrpcWriteStreamBase;
import io.vertx.grpc.server.GrpcProtocol;
import io.vertx.grpc.server.GrpcServerResponse;
import io.vertx.grpc.server.StatusException;

import java.util.*;
import java.util.regex.Pattern;

/**
 * @author <a href="mailto:julien@julienviet.com">Julien Viet</a>
 */
public final class GrpcServerResponseImpl<Req, Resp> extends GrpcWriteStreamBase<GrpcServerResponseImpl<Req, Resp>, Resp> implements GrpcServerResponse<Req, Resp> {

  private static final Pattern COMMA_SEPARATOR = Pattern.compile(" *, *");
  private static final Set<String> GZIP_ACCEPT_ENCODING = Collections.singleton("gzip");

  private final GrpcServerRequestImpl<Req, Resp> request;
  private final GrpcOutboundStream outbound;
  private GrpcStatus status = GrpcStatus.OK;
  private String statusMessage;
  private Set<String> acceptedEncodings;

  public GrpcServerResponseImpl(ContextInternal context,
                                GrpcServerRequestImpl<Req, Resp> request,
                                GrpcOutboundStream outbound,
                                GrpcProtocol protocol,
                                GrpcMessageEncoder<Resp> encoder) {
    this(context, request, outbound, protocol, encoder, Long.MAX_VALUE);
  }

  public GrpcServerResponseImpl(ContextInternal context,
                                GrpcServerRequestImpl<Req, Resp> request,
                                GrpcOutboundStream outbound,
                                GrpcProtocol protocol,
                                GrpcMessageEncoder<Resp> encoder,
                                long maxMessageSize) {
    super(context, encoder, maxMessageSize);
    this.outbound = outbound;
    this.request = request;
  }

  @Override
  public GrpcServerResponse<Req, Resp> setWriteQueueMaxSize(int maxSize) {
    outbound.setWriteQueueMaxSize(maxSize);
    return this;
  }

  @Override
  public GrpcServerResponse<Req, Resp> drainHandler(@Nullable Handler<Void> handler) {
    outbound.drainHandler(handler);
    return this;
  }

  @Override
  public boolean writeQueueFull() {
    return outbound.writeQueueFull();
  }

  public GrpcServerResponse<Req, Resp> status(GrpcStatus status) {
    if (isTrailersSent()) {
      throw new IllegalStateException("Trailers have already been sent");
    }
    this.status = Objects.requireNonNull(status);
    return this;
  }

  @Override
  public GrpcServerResponse<Req, Resp> statusMessage(String msg) {
    if (isTrailersSent()) {
      throw new IllegalStateException("Trailers have already been sent");
    }
    this.statusMessage = msg;
    return this;
  }

  public void handleTimeout() {
    if (!isCancelled()) {
      if (!isTrailersSent()) {
        status(GrpcStatus.DEADLINE_EXCEEDED);
        end();
      } else {
        cancel();
      }
    }
  }

  public void fail(Throwable failure) {
    if (failure instanceof StatusException) {
      StatusException se = (StatusException) failure;
      this.status = se.status();
      this.statusMessage = se.message();
    } else {
      this.status = mapStatus(failure);
    }
    end();
  }

  public GrpcStatus status() {
    return status;
  }

  @Override
  public Set<String> acceptedEncodings() {
    if (acceptedEncodings == null) {
      String acceptEncodingHeader = request.headers().get("grpc-accept-encoding");
      if (acceptEncodingHeader != null) {
        if (acceptEncodingHeader.equals("gzip")) {
          acceptedEncodings = GZIP_ACCEPT_ENCODING;
        } else {
          acceptedEncodings = new HashSet<>(2);
          String[] encodings = COMMA_SEPARATOR.split(acceptEncodingHeader);
          for (String encoding : encodings) {
            acceptedEncodings.add(encoding.trim());
          }
        }
      } else {
        acceptedEncodings = Collections.emptySet();
      }
    }
    return acceptedEncodings;
  }

  protected boolean sendCancel() {
    if (!isTrailersSent()) {
      status(GrpcStatus.CANCELLED);
      end();
      return true;
    } else {
      // Can this happen ?
      return false;
    }
  }

  protected Future<Void> sendTrailers(MultiMap grpcTrailers) {
    handleStatus(status);
    request.cancelTimeout();
    return outbound.write(new DefaultGrpcTrailersFrame(status, statusMessage, grpcTrailers));
  }

  @Override
  protected Future<Void> sendMessage(GrpcMessage message) {
    return outbound.write(new DefaultGrpcMessageFrame(message));
  }

  @Override
  protected Future<Void> sendHeaders(WireFormat wireFormat, String encoding, MultiMap headers) {
    return outbound.write(new DefaultGrpcHeadersFrame(format, encoding, headers));
  }

  private static GrpcStatus mapStatus(Throwable t) {
    if (t instanceof StatusException) {
      return ((StatusException)t).status();
    } else if (t instanceof UnsupportedOperationException) {
      return GrpcStatus.UNIMPLEMENTED;
    } else if (t instanceof CodecException) {
      // A message that cannot be encoded is INTERNAL, see: grpc-java (ServerCallImpl) and grpc-go
      return GrpcStatus.INTERNAL;
    } else {
      return GrpcStatus.UNKNOWN;
    }
  }
}
