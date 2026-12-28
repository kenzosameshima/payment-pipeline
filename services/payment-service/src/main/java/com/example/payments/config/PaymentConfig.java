package com.example.payments.config;

import com.example.payments.provider.ProviderProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties({PaymentProperties.class, ProviderProperties.class})
public class PaymentConfig {
}
