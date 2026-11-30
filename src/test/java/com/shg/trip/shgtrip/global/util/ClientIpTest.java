package com.shg.trip.shgtrip.global.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

class ClientIpTest {

    private static MockHttpServletRequest request(String header) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("10.0.3.7");
        if (header != null) req.addHeader(ClientIp.HEADER, header);
        return req;
    }

    @Test
    @DisplayName("IPv6는 같은 /64 주소를 한 사람으로 묶어 주소를 바꿔 가며 상한을 피하지 못한다")
    void ipv6GroupedBy64() {
        assertThat(ClientIp.resolve(request("2001:db8:85a3:12:0:8a2e:370:7334")))
                .isEqualTo(ClientIp.resolve(request("2001:db8:85a3:12:ffff::1")))
                .isEqualTo("2001:0db8:85a3:0012::/64");
        assertThat(ClientIp.resolve(request("203.0.113.9"))).isEqualTo("203.0.113.9");
    }

    @Test
    @DisplayName("BFF가 넘긴 값이 없거나 주소 모양이 아니면 forwarded는 null이고 resolve는 접속 주소를 쓴다")
    void missingOrInvalidHeader() {
        assertThat(ClientIp.forwarded(request(null))).isNull();
        assertThat(ClientIp.forwarded(request("evil.example.com"))).isNull();
        assertThat(ClientIp.resolve(request("1.2.3.4, 5.6.7.8"))).isEqualTo("10.0.3.7");
    }
}
