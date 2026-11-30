package com.shg.trip.shgtrip.global.util;

import jakarta.servlet.http.HttpServletRequest;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.regex.Pattern;

/**
 * 요청 상한에 쓰는 브라우저 IP. 백엔드는 내부 ALB 뒤에서 BFF(웹 서버)만 부를 수 있어, BFF가 공개 ALB의
 * X-Forwarded-For 마지막 값으로 정한 {@value #HEADER}를 믿는다. 이 헤더를 믿을 수 있는 것은 보안 그룹이 백엔드 직접 접근을 막기 때문이다.
 * IPv6는 한 가입자가 /64 안에서 주소를 바꿔 가며 상한을 피할 수 있어 /64로 묶는다.
 */
public final class ClientIp {

    public static final String HEADER = "X-Client-Ip";
    private static final Pattern IP_LITERAL = Pattern.compile("^[0-9a-fA-F:.]{2,45}$");

    private ClientIp() {
    }

    /** BFF가 넘긴 브라우저 IP. 없으면 null이다(내부 호출·헤더 누락). */
    public static String forwarded(HttpServletRequest request) {
        String value = request.getHeader(HEADER);
        return value == null || !IP_LITERAL.matcher(value.trim()).matches() ? null : bucket(value.trim());
    }

    /** {@link #forwarded}가 없으면 접속 주소를 쓴다. 로컬 실행처럼 BFF를 거치지 않는 경우다. */
    public static String resolve(HttpServletRequest request) {
        String forwarded = forwarded(request);
        return forwarded != null ? forwarded : bucket(request.getRemoteAddr());
    }

    static String bucket(String ip) {
        if (ip == null || !ip.contains(":") || !IP_LITERAL.matcher(ip).matches()) return ip;
        try {
            // 숫자 주소만 받으므로 이름 조회가 일어나지 않는다.
            InetAddress address = InetAddress.getByName(ip);
            if (!(address instanceof Inet6Address)) return address.getHostAddress();
            byte[] b = address.getAddress();
            return String.format("%02x%02x:%02x%02x:%02x%02x:%02x%02x::/64",
                    b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7]);
        } catch (Exception e) {
            return ip;
        }
    }
}
