package com.oracle.demo.configwebhook;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.web.servlet.ServletComponentScan;

@SpringBootApplication
@ServletComponentScan
public class ConfigWebhookApplication {
    public static void main(String[] args) {
        SpringApplication.run(ConfigWebhookApplication.class, args);
    }
}
