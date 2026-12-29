package edu.academic.workspace.weixin;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class WeixinClients {
    @Bean
    WeixinClient weixinClient(ObjectMapper mapper) {
        return new WeixinClient(mapper, WeixinClient.DEFAULT_ORIGIN);
    }
}
