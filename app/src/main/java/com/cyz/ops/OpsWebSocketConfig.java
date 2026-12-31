package com.cyz.ops;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.server.standard.ServerEndpointExporter;

/**
 * 运维台 WebSocket 配置：注册 @ServerEndpoint 端点（内嵌 Tomcat）。
 */
@Configuration
public class OpsWebSocketConfig {

    @Bean
    public ServerEndpointExporter serverEndpointExporter() {
        return new ServerEndpointExporter();
    }
}
