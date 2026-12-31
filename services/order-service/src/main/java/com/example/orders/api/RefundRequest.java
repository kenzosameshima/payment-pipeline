package com.example.orders.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** @param note why; it is kept with the record of the intervention */
public record RefundRequest(@NotBlank @Size(max = 500, message = "a note has at most 500 characters")
        @Pattern(regexp = "[^\\x00]*", message = "a note has no null character") String note) {
}
