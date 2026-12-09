package io.vertx.grpc.server.tests.web;

import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpVersion;

public class TextServerHttp2Test extends TextServerTest {

  @Override
  protected HttpClientOptions httpClientOptions() {
    return new HttpClientOptions().setProtocolVersion(HttpVersion.HTTP_2).setHttp2ClearTextUpgrade(false);
  }
}
