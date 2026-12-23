package com.ticketing;

import java.security.Security;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfigurationExcludeFilter;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.ComponentScan.Filter;
import org.springframework.context.annotation.FilterType;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@ConfigurationPropertiesScan
// Khai báo lại để thêm DeploymentFilter; hai filter đầu là mặc định của @SpringBootApplication
@ComponentScan(excludeFilters = @Filter(type = FilterType.CUSTOM,
		classes = { TypeExcludeFilter.class, AutoConfigurationExcludeFilter.class, DeploymentFilter.class }))
@EnableScheduling
public class TicketingPlatformApplication {

	public static void main(String[] args) {
		// JVM nhớ địa chỉ IP của một tên trong 30 giây: máy khác lên thay dưới cùng tên mà app vẫn gọi vào máy cũ
		Security.setProperty("networkaddress.cache.ttl", "3");
		Security.setProperty("networkaddress.cache.negative.ttl", "1");
		SpringApplication.run(TicketingPlatformApplication.class, args);
	}

}
