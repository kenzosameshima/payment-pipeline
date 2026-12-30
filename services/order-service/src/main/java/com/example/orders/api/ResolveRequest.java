package com.example.orders.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * @param status how to close the order. Text and not an enum, because Jackson would read a number as one of an enum's values
 * @param note   why; it is kept with the record of the intervention
 */
public record ResolveRequest(
        @NotNull @Pattern(regexp = "CONFIRMED|CANCELLED", message = "status must be CONFIRMED or CANCELLED") String status,
        @NotBlank @Size(max = 500, message = "a note has at most 500 characters")
        @Pattern(regexp = "[^\\x00]*", message = "a note has no null character") String note) {
}
