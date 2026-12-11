package com.github.tvbox.osc.util;

import com.github.tvbox.osc.util.SSL.SSLSocketFactoryCompat;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import okhttp3.OkHttpClient;

/**
 * 最小桩：为 catvod 引擎提供 OkHttpClient 工厂（信任自签名 + 合理超时）。
 * 原 osc 版还承载 picasso/danmu 等，引擎用不到的都裁掉了。
 */
public class OkGoHelper {
    public static okhttp3.dnsoverhttps.DnsOverHttps dnsOverHttps;
    private static OkHttpClient defaultClient;
    private static OkHttpClient noRedirectClient;

    private static X509TrustManager trustAllManager() {
        return new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) { }
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) { }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
    }

    private static OkHttpClient.Builder base() {
        OkHttpClient.Builder builder = new OkHttpClient.Builder();
        try {
            X509TrustManager tm = trustAllManager();
            SSLContext ssl = SSLContext.getInstance("TLS");
            ssl.init(null, new TrustManager[]{tm}, new SecureRandom());
            builder.sslSocketFactory(new SSLSocketFactoryCompat(tm), tm)
                .hostnameVerifier((hostname, session) -> true);
        } catch (Throwable ignored) {
        }
        builder.connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true);
        return builder;
    }

    public static synchronized OkHttpClient getDefaultClient() {
        if (defaultClient == null) defaultClient = base().build();
        return defaultClient;
    }

    public static synchronized OkHttpClient getNoRedirectClient() {
        if (noRedirectClient == null) noRedirectClient = base().followRedirects(false).build();
        return noRedirectClient;
    }

    public static java.net.ProxySelector proxySelector() {
        return ProxySelectorNoop.INSTANCE;
    }

    public static okhttp3.Authenticator proxyAuthenticator() {
        return null;
    }

    private static final class ProxySelectorNoop extends java.net.ProxySelector {
        static final ProxySelectorNoop INSTANCE = new ProxySelectorNoop();
        @Override public java.util.List<java.net.Proxy> select(java.net.URI uri) {
            return java.util.Collections.singletonList(java.net.Proxy.NO_PROXY);
        }
        @Override public void connectFailed(java.net.URI uri, java.net.SocketAddress sa, java.io.IOException ioe) { }
        static { }
    }
}
