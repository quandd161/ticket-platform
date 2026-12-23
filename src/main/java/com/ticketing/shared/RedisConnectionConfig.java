package com.ticketing.shared;

import java.time.Duration;

import org.springframework.boot.data.redis.autoconfigure.ClientResourcesBuilderCustomizer;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.lettuce.core.SocketOptions;
import io.lettuce.core.SocketOptions.KeepAliveOptions;
import io.lettuce.core.SocketOptions.TcpUserTimeoutOptions;
import io.lettuce.core.resource.Delay;
import io.netty.resolver.DefaultAddressResolverGroup;

/**
 * Bỏ kết nối tới máy Redis đã biến mất (mất điện, đứt mạng: không ai báo đóng kết nối). Mọi luồng dùng chung một kết nối và Lettuce chỉ nối lại
 * khi kết nối cũ đứt, mà mặc định Linux đợi khoảng 15 phút: replica đã lên thay từ lâu mà app vẫn đứng (ADR-0021, scripts/chaos.sh).
 */
@Configuration
class RedisConnectionConfig {

    private static final Duration GIVE_UP_AFTER = Duration.ofSeconds(5);

    @Bean
    LettuceClientOptionsBuilderCustomizer dropDeadRedisConnections() {
        SocketOptions options = SocketOptions.builder().connectTimeout(Duration.ofSeconds(2))
                // Đang có lệnh gửi đi mà không ai xác nhận. Cần netty epoll (build.gradle.kts), NIO không có tuỳ chọn này
                .tcpUserTimeout(TcpUserTimeoutOptions.builder().enable().tcpUserTimeout(GIVE_UP_AFTER).build())
                // Không có gì đang gửi
                .keepAlive(KeepAliveOptions.builder().enable().idle(GIVE_UP_AFTER).interval(Duration.ofSeconds(1)).count(3).build()).build();
        return builder -> builder.socketOptions(options);
    }

    /** Bộ phân giải DNS riêng của netty nhớ IP theo TTL của DNS server (Docker: 10 phút). Dùng của JVM, chỉ nhớ 3 giây (TicketingPlatformApplication). */
    @Bean
    ClientResourcesBuilderCustomizer reconnectQuicklyToTheCurrentAddress() {
        return builder -> builder.addressResolverGroup(DefaultAddressResolverGroup.INSTANCE)
                // Mặc định giãn dần tới 30 giây: Redis chết 15 giây thì app đứng thêm gần nửa phút sau khi nó đã sống lại
                .reconnectDelay(Delay.constant(Duration.ofMillis(500)));
    }
}
