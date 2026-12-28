package com.payflow.transactions.web;

import jakarta.validation.constraints.NotBlank;

/** Login request body for POST /auth/login. */
public record LoginRequest(
        @NotBlank String username,
        @NotBlank String password
) {}
