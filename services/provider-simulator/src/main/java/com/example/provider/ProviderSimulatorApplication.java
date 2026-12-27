package com.example.provider;

public final class ProviderSimulatorApplication {

    private ProviderSimulatorApplication() {
    }

    public static void main(String[] args) {
        ProviderSimulator simulator = ProviderSimulator.start(Integer.parseInt(System.getenv().getOrDefault("PORT", "8090")));
        System.out.println("Payment provider simulator listening on " + simulator.url());
    }
}
