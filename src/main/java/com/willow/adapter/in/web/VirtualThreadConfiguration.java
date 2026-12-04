package com.willow.adapter.in.web;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Configuration
public class VirtualThreadConfiguration {

    @Bean(name = "willowVirtualThreadExecutor", destroyMethod = "close")
    ExecutorService willowVirtualThreadExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }
}
