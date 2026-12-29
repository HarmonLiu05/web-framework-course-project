package edu.academic.workspace;

import edu.academic.workspace.weixin.WeixinGateway;
import java.time.Clock;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
@ConfigurationPropertiesScan
public class AcademicApplication {
    public static void main(String[] args) {
        if (args.length > 0 && "weixin".equals(args[0])) {
            System.exit(WeixinGateway.run(args));
            return;
        }
        SpringApplication.run(AcademicApplication.class, args);
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
