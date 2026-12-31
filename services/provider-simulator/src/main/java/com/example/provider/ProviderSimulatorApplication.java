package com.example.provider;

import java.util.Map;

public final class ProviderSimulatorApplication {

    private ProviderSimulatorApplication() {
    }

    public static void main(String[] args) {
        System.out.println("Payment provider simulator listening on " + start(System.getenv()).url());
    }

    /** Without a key it does not start: it would do what anybody asks. Faults stay off unless they are asked for. */
    static ProviderSimulator start(Map<String, String> environment) {
        String apiKey = environment.getOrDefault("PROVIDER_API_KEY", "");
        if (apiKey.isBlank()) {
            throw new IllegalArgumentException("PROVIDER_API_KEY is not set");
        }
        return ProviderSimulator.start(Integer.parseInt(environment.getOrDefault("PORT", "8090")), apiKey,
                "true".equals(environment.get("SIMULATOR_FAULTS_ENABLED")));
    }
}
