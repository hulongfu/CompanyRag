package com.company.rag.mcp.client;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 针对 HttpMcpClient 域名/IP 判定的单元测试。
 * <p>
 * 目的：只有 MCP 端点是"域名"时才启用 IPv6 优先 resolver，
 * IP 直连必须保持系统默认解析。这里验证判定边界，避免误判影响连接策略。
 */
class HttpMcpUrlTest {

    /* ---------- 域名（应启用 IPv6 优先 resolver） ---------- */

    @Test
    @DisplayName("https 域名应判定为域名")
    void httpsDomain() {
        assertTrue(HttpMcpClient.isDomainHost("https://search.parallel.ai/mcp"));
    }

    @Test
    @DisplayName("http 域名应判定为域名")
    void httpDomain() {
        assertTrue(HttpMcpClient.isDomainHost("http://mcp.example.com/mcp"));
    }

    @Test
    @DisplayName("带子域与端口号的域名应判定为域名")
    void domainWithPort() {
        assertTrue(HttpMcpClient.isDomainHost("https://api.internal.example.com:8443/mcp"));
    }

    @Test
    @DisplayName("localhost 应判定为域名（走默认解析，不受 IPv6 优先影响，保证本地可用）")
    void localhostIsDomain() {
        assertTrue(HttpMcpClient.isDomainHost("http://localhost:8089/mcp"));
    }

    /* ---------- IP 直连（保持默认解析） ---------- */

    @Test
    @DisplayName("IPv4 字面量应判定为非域名")
    void ipv4Host() {
        assertFalse(HttpMcpClient.isDomainHost("https://104.18.15.59/mcp"));
    }

    @Test
    @DisplayName("带端口的 IPv4 字面量应判定为非域名")
    void ipv4HostWithPort() {
        assertFalse(HttpMcpClient.isDomainHost("https://10.0.0.1:443/mcp"));
    }

    @Test
    @DisplayName("方括号 IPv6 字面量应判定为非域名")
    void ipv6Host() {
        assertFalse(HttpMcpClient.isDomainHost("https://[2606:4700::6812:f3b]/mcp"));
    }

    /* ---------- 边界场景 ---------- */

    @Test
    @DisplayName("非法 URL 应保守判定为非域名（避免对畸形配置启用自定义 resolver）")
    void invalidUrl() {
        assertFalse(HttpMcpClient.isDomainHost("not a url"));
    }

    @Test
    @DisplayName("null 输入应判定为非域名")
    void nullInput() {
        assertFalse(HttpMcpClient.isDomainHost(null));
    }

    @Test
    @DisplayName("空字符串应判定为非域名")
    void emptyInput() {
        assertFalse(HttpMcpClient.isDomainHost(""));
    }

    @Test
    @DisplayName("无主机信息的 URL 应判定为非域名")
    void urlWithoutHost() {
        assertFalse(HttpMcpClient.isDomainHost("https:///mcp"));
    }

    /* ---------- 纯 IP 字面量判定辅助逻辑 ---------- */

    @Test
    @DisplayName("合法 IPv4 字面量识别")
    void ipv4Literal() {
        assertTrue(HttpMcpClient.isIpLiteral("192.168.1.1"));
        assertTrue(HttpMcpClient.isIpLiteral("0.0.0.0"));
        assertTrue(HttpMcpClient.isIpLiteral("255.255.255.255"));
    }

    @Test
    @DisplayName("非法 IPv4（越界/段数不符）不识别为 IP 字面量")
    void invalidIpv4Literal() {
        assertFalse(HttpMcpClient.isIpLiteral("256.1.1.1"));
        assertFalse(HttpMcpClient.isIpLiteral("10.0.1"));
        assertFalse(HttpMcpClient.isIpLiteral("1.2.3.4.5"));
        assertFalse(HttpMcpClient.isIpLiteral("a.b.c.d"));
    }

    @Test
    @DisplayName("IPv6 字面量靠冒号识别")
    void ipv6Literal() {
        assertTrue(HttpMcpClient.isIpLiteral("2606:4700::6812:f3b"));
        assertTrue(HttpMcpClient.isIpLiteral("::1"));
    }

    @Test
    @DisplayName("域名不识别为 IP 字面量")
    void domainNotIpLiteral() {
        assertFalse(HttpMcpClient.isIpLiteral("search.parallel.ai"));
        assertFalse(HttpMcpClient.isIpLiteral("test"));
    }
}
