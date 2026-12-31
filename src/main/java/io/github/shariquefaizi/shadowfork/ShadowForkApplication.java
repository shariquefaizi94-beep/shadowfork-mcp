package io.github.shariquefaizi.shadowfork;

import io.github.shariquefaizi.shadowfork.config.ShadowForkProperties;
import java.util.Arrays;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(ShadowForkProperties.class)
public class ShadowForkApplication {

    public static void main(String[] args) {
        // Both run once and exit, without the MCP server.
        boolean once = Arrays.asList(args).contains("--demo") || Arrays.asList(args).contains("--replay");
        SpringApplication app = new SpringApplication(ShadowForkApplication.class);
        app.setBannerMode(Banner.Mode.OFF);
        app.setLogStartupInfo(!once);
        if (once) {
            app.setWebApplicationType(WebApplicationType.NONE);
        }
        var context = app.run(args);
        if (once) {
            System.exit(SpringApplication.exit(context));
        }
    }
}
