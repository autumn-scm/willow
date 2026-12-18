package com.willow.adapter.out;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.adapter.out.model.ModelRoutingProperties;
import com.willow.adapter.out.scanner.ScannerProperties;
import com.willow.application.usecase.FixerProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties({ModelRoutingProperties.class, ScannerProperties.class, FixerProperties.class})
class AdapterJsonConfiguration {

    @Bean
    ObjectMapper objectMapper() {
        return new ObjectMapper();
    }
}
