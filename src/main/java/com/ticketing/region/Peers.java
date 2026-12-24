package com.ticketing.region;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** Gọi sang app của cụm khác, ở ngay trong vùng này nên không tốn vòng mạng xa. App đó có thể đang nối vào bản sao: chỉ dùng để đọc. */
@Component
public class Peers {

    public static final String TOKEN_HEADER = "X-Region-Token";

    private final Map<Integer, RestClient> clients;

    Peers(RegionProperties props) {
        clients = props.peers().entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, e -> {
            var requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(1)).build());
            requests.setReadTimeout(Duration.ofSeconds(3));
            return RestClient.builder().requestFactory(requests).baseUrl(e.getValue()).defaultHeader(TOKEN_HEADER, props.token()).build();
        }));
    }

    public boolean knows(int cell) {
        return clients.containsKey(cell);
    }

    public RestClient of(int cell) {
        RestClient client = clients.get(cell);
        if (client == null) {
            throw new IllegalArgumentException("Unknown cell " + cell);
        }
        return client;
    }
}
