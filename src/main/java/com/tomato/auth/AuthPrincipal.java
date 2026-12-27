package com.tomato.auth;

public record AuthPrincipal(String actorId, String role) {

    public boolean isAdmin() {
        return "admin".equalsIgnoreCase(role);
    }
}
