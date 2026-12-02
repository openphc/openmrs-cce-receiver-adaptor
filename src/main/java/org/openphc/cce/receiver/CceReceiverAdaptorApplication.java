package org.openphc.cce.receiver;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties
public class CceReceiverAdaptorApplication {

    public static void main(String[] args) {
        SpringApplication.run(CceReceiverAdaptorApplication.class, args);
    }
}
