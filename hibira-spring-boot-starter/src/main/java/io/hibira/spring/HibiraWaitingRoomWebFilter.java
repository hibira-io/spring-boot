package io.hibira.spring;

import io.hibira.WaitingRoom;
import java.nio.charset.StandardCharsets;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Sends visitors without a waiting room pass to the Hibira queue (WebFlux).
 * Admitted exchanges carry the {@link WaitingRoom.Pass} in the attribute
 * {@value WaitingRoom#ATTRIBUTE}.
 */
public class HibiraWaitingRoomWebFilter implements WebFilter {

    private final HibiraWaitingRooms rooms;

    public HibiraWaitingRoomWebFilter(HibiraWaitingRooms rooms) {
        this.rooms = rooms;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var request = exchange.getRequest();
        WaitingRoom.Options room = rooms.roomFor(request.getPath().pathWithinApplication().value());
        if (room == null) {
            return chain.filter(exchange);
        }
        HttpCookie cookie = request.getCookies().getFirst(room.cookieName());
        WaitingRoom.Decision decided = rooms.decide(room, request.getURI().toString(), request.getMethod().name(),
                cookie == null ? null : cookie.getValue());
        if (!rooms.needsFailOpenCheck(decided)) {
            return respond(exchange, chain, decided);
        }
        return Mono.fromCallable(() -> rooms.applyFailOpen(room, decided))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(d -> respond(exchange, chain, d));
    }

    private Mono<Void> respond(ServerWebExchange exchange, WebFilterChain chain, WaitingRoom.Decision d) {
        if (d.allowed()) {
            if (d.failOpen()) {
                exchange.getAttributes().put(WaitingRoom.FAIL_OPEN_ATTRIBUTE, Boolean.TRUE);
            } else {
                exchange.getAttributes().put(WaitingRoom.ATTRIBUTE, d.pass());
            }
            return chain.filter(exchange);
        }
        ServerHttpResponse response = exchange.getResponse();
        response.getHeaders().setCacheControl("no-store");
        if (d.action() == WaitingRoom.Action.DENY) {
            response.setStatusCode(HttpStatus.FORBIDDEN);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            return response.writeWith(Mono.just(response.bufferFactory().wrap(WaitingRoom.DENY_BODY.getBytes(StandardCharsets.UTF_8))));
        }
        if (d.setCookie() != null) {
            response.getHeaders().add(HttpHeaders.SET_COOKIE, d.setCookie());
        }
        response.setStatusCode(HttpStatus.FOUND);
        response.getHeaders().set(HttpHeaders.LOCATION, d.location());
        return response.setComplete();
    }
}
