package com.shg.trip.shgtrip.global.security;

public record UserPrincipal(Long id, String role) {

    public boolean guest() {
        return "GUEST".equals(role);
    }
}
