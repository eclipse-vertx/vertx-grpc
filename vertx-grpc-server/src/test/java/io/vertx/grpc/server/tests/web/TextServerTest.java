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

package io.vertx.grpc.server.tests.web;

import com.google.protobuf.Message;
import io.vertx.core.MultiMap;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpMethod;
import io.vertx.ext.unit.TestContext;
import io.vertx.grpc.common.GrpcHeaderNames;
import io.vertx.grpc.common.GrpcStatus;
import io.vertx.tests.server.grpc.web.EchoRequest;
import io.vertx.tests.server.grpc.web.EchoResponse;
import org.junit.Test;

import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;

import static io.vertx.core.http.HttpHeaders.ACCEPT;
import static io.vertx.core.http.HttpHeaders.CONTENT_TYPE;
import static io.vertx.grpc.common.GrpcMediaType.GRPC_WEB_TEXT;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Tests for gRPC-Web server using the text (base64) protocol.
 */
public class TextServerTest extends ServerTestBase {

  private static final Base64.Encoder ENCODER = Base64.getEncoder();
  private static final Base64.Decoder DECODER = Base64.getDecoder();

  @Override
  protected MultiMap requestHeaders() {
    return HttpHeaders.headers()
      .add(ACCEPT, GRPC_WEB_TEXT)
      .add(CONTENT_TYPE, GRPC_WEB_TEXT)
      .add(USER_AGENT, GRPC_WEB_JAVASCRIPT_0_1)
      .add(GRPC_WEB, TRUE);
  }

  @Override
  protected CharSequence responseContentType() {
    return "application/grpc-web-text";
  }

  @Override
  protected Buffer encode(Message message) {
    Buffer buffer = super.encode(message);
    // The whole message must be encoded at once when sending
    return Buffer.buffer(ENCODER.encode(buffer.getBytes()));
  }

  @Override
  protected Buffer decodeBody(Buffer buffer) {
    // The server sends base64 encoded chunks of arbitrary size
    // All we know is that a 4-bytes block is always a valid base64 payload
    assertEquals(0, buffer.length() % 4);
    Buffer res = Buffer.buffer();
    for (int i = 0; i < buffer.length(); i += 4) {
      byte[] block = buffer.getBytes(i, i + 4);
      res.appendBytes(DECODER.decode(block));
    }
    return res;
  }

  @Test
  public void testInvalidBase64(TestContext should) {
    httpClient.request(HttpMethod.POST, TEST_SERVICE + "/UnaryCall").compose(req -> {
      req.headers().addAll(requestHeaders());
      Buffer text = encode(EchoRequest.newBuilder().setPayload("foobar").build());
      // Not a base64 character
      text.setByte(text.length() / 2, (byte) '!');
      return req.send(text).compose(response -> response.body().map(response));
    }).onComplete(should.asyncAssertSuccess(response -> {
      should.verify(v -> {
        assertEquals(200, response.statusCode());
        assertEquals("" + GrpcStatus.CANCELLED, response.getHeader(GrpcHeaderNames.GRPC_STATUS));
        assertEquals(0, response.body().result().length());
      });
    }));
  }

  @Test
  public void testMissingFinalPadding(TestContext should) {
    String payload = "foo";
    httpClient.request(HttpMethod.POST, TEST_SERVICE + "/UnaryCall").compose(req -> {
      req.headers().addAll(requestHeaders());
      String text = encode(EchoRequest.newBuilder().setPayload(payload).build()).toString();
      assertTrue(text.endsWith("=="));
      return req.send(text.substring(0, text.length() - 2)).compose(response -> response.body().map(response));
    }).onComplete(should.asyncAssertSuccess(response -> should.verify(v -> {
      assertEquals(200, response.statusCode());

      Buffer body = decodeBody(response.body().result());
      int pos = 0;

      Buffer prefix = body.getBuffer(pos, PREFIX_SIZE);
      assertEquals(0x00, prefix.getUnsignedByte(0)); // Uncompressed message
      int len = prefix.getInt(1);
      pos += PREFIX_SIZE;

      EchoResponse echoResponse = parseEchoResponse(body.getBuffer(pos, pos + len));
      assertEquals(payload, echoResponse.getPayload());
      pos += len;

      Buffer trailer = body.getBuffer(pos, body.length());
      assertEquals(0x80, trailer.getUnsignedByte(0)); // Uncompressed trailer
      len = trailer.getInt(1);
      assertEquals(STATUS_OK, trailer.getBuffer(PREFIX_SIZE, PREFIX_SIZE + len).toString());
    })));
  }

  @Test
  public void testWhitespace(TestContext should) {
    Random rnd = ThreadLocalRandom.current();
    List<String> payloads = Arrays.asList("foo", "barbaz", "x".repeat(1024), "");
    List<String> whitespaces = Arrays.asList("\r\n", "\n", " ", "\t");
    httpClient.request(HttpMethod.POST, TEST_SERVICE + "/ConcatCall").compose(req -> {
      req.setChunked(true);
      req.headers().addAll(requestHeaders());
      Buffer buffer = Buffer.buffer();
      for (String payload : payloads) {
        Buffer text = encode(EchoRequest.newBuilder().setPayload(payload).build());
        // Whitespace every 7 characters, so that it does not fall on the boundaries of the 4 characters groups
        for (int pos = 0; pos < text.length(); pos += 7) {
          buffer.appendBuffer(text, pos, Math.min(7, text.length() - pos));
          buffer.appendString(whitespaces.get(rnd.nextInt(whitespaces.size())));
        }
      }
      // Make sure the server will get blocks of arbitrary size
      int length = buffer.length();
      for (int pos = 0, written; pos < length; pos += written) {
        written = Math.min(length - pos, 1 + rnd.nextInt(64));
        req.write(buffer.getBuffer(pos, pos + written));
      }
      req.end();
      return req.response().compose(response -> response.body().map(response));
    }).onComplete(should.asyncAssertSuccess(response -> should.verify(v -> {
      assertEquals(200, response.statusCode());

      Buffer body = decodeBody(response.body().result());
      int pos = 0;

      Buffer prefix = body.getBuffer(pos, PREFIX_SIZE);
      assertEquals(0x00, prefix.getUnsignedByte(0)); // Uncompressed message
      int len = prefix.getInt(1);
      pos += PREFIX_SIZE;

      EchoResponse echoResponse = parseEchoResponse(body.getBuffer(pos, pos + len));
      assertEquals(String.join("", payloads), echoResponse.getPayload());
      pos += len;

      Buffer trailer = body.getBuffer(pos, body.length());
      assertEquals(0x80, trailer.getUnsignedByte(0)); // Uncompressed trailer
      len = trailer.getInt(1);
      assertEquals(STATUS_OK, trailer.getBuffer(PREFIX_SIZE, PREFIX_SIZE + len).toString());
    })));
  }
}
