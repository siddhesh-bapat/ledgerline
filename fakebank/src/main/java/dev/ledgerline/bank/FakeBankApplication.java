package dev.ledgerline.bank;

import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;

@SpringBootApplication
public class FakeBankApplication {
    public static SpringApplicationBuilder builder() {
        return new SpringApplicationBuilder(FakeBankApplication.class).properties("spring.config.name=fakebank");
    }

    public static void main(String[] args) {
        builder().run(args);
    }
}
