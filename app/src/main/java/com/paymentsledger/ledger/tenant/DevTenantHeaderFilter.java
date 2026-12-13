package com.paymentsledger.ledger.tenant;

import java.io.IOException;

import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

// TEMPORARY, for development only. Lets us pick the tenant with an "X-Tenant-Id" header
// until real API-key authentication exists. DELETE this file when the auth filter is merged.
@Component
public class DevTenantHeaderFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("X-Tenant-Id");
        if (request.getAttribute("tenantId") == null && header != null && header.matches("\\d{1,18}")) {
            request.setAttribute("tenantId", Long.parseLong(header));
        }
        chain.doFilter(request, response);
    }
}