package ru.origami.websocket;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.messaging.converter.*;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandler;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ConcurrentTaskScheduler;
import org.springframework.web.client.RestClient;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.WebSocketClient;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;
import org.springframework.web.socket.sockjs.client.InfoReceiver;
import org.springframework.web.socket.sockjs.client.RestClientXhrTransport;
import org.springframework.web.socket.sockjs.client.SockJsClient;
import org.springframework.web.socket.sockjs.client.WebSocketTransport;
import ru.origami.testit_allure.annotations.Step;
import ru.origami.websocket.models.WsTopic;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.net.URI;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.fail;
import static ru.origami.common.environment.Language.getLangValue;
import static ru.origami.testit_allure.allure.java_commons.Allure.getLifecycle;
import static ru.origami.websocket.WsStompSessionHandler.UNSUBSCRIBE_RECEIPT_TIMEOUT_MS;
import static ru.origami.websocket.attachment.WsAttachment.attachResultsToAllure;

/**
 * Класс, реализующий шаги для работы с WebSocket
 */
@Slf4j
public class WsSteps {

    protected WsProperties properties;

    private Map<WsTopic, WsStompSessionHandler> handlers = new HashMap<>();

    private static final Long DEFAULT_WAITING_TIME = 2000L;

    private static final TaskScheduler RECEIPT_SCHEDULER = new ConcurrentTaskScheduler(
            Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon()
                    .name("origami-stomp-receipts").factory()));

    private StompSession connect(WsTopic wsTopic, StompSessionHandler sessionHandler, String token) {
        if (properties == null) {
            handlers.remove(wsTopic);
            fail(getLangValue("websocket.props.null"));
        }

        try {
            StandardWebSocketClient simpleWebSocketClient = new StandardWebSocketClient();
            TrustManager[] trustAllCerts = new TrustManager[]{
                    new X509TrustManager() {
                        public X509Certificate[] getAcceptedIssuers() {
                            return null;
                        }

                        public void checkClientTrusted(X509Certificate[] certs, String authType) {
                        }

                        public void checkServerTrusted(X509Certificate[] certs, String authType) {
                        }
                    }
            };

            SSLContext sc = SSLContext.getInstance("SSL");
            sc.init(null, trustAllCerts, new java.security.SecureRandom());
            HttpsURLConnection.setDefaultSSLSocketFactory(sc.getSocketFactory());

            Map<String, Object> props = new HashMap<>();
            props.put("org.apache.tomcat.websocket.SSL_CONTEXT", sc);
            simpleWebSocketClient.setUserProperties(props);

            SockJsClient sockJsClient = new SockJsClient(List.of(new SockJsWebSocketTransport(simpleWebSocketClient)));
            WebSocketStompClient stompClient = new WebSocketStompClient(sockJsClient);
            stompClient.setTaskScheduler(RECEIPT_SCHEDULER);
            stompClient.setDefaultHeartbeat(new long[]{0, 0});
            stompClient.setReceiptTimeLimit(UNSUBSCRIBE_RECEIPT_TIMEOUT_MS);

            List<MessageConverter> converters = new ArrayList<>();
            converters.add(new JacksonJsonMessageConverter(JsonMapper.builder()
                    .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)));
            converters.add(new StringMessageConverter());
            converters.add(new SimpleMessageConverter());
            stompClient.setMessageConverter(new CompositeMessageConverter(converters));
            String ws = properties.isWithWss() ? "wss" : "ws";
            String connectionString = Objects.isNull(properties.getPort())
                    ? String.format("%s://%s/%s", ws, properties.getUrl(), properties.getEndpoint())
                    : String.format("%s://%s:%s/%s", ws, properties.getUrl(), properties.getPort(), properties.getEndpoint());
            WebSocketHttpHeaders headers = null;

            if (Objects.nonNull(token)) {
                headers = new WebSocketHttpHeaders();
                headers.add("Authorization", String.format("Bearer %s", token));
            }

            return stompClient.connectAsync(connectionString, headers, sessionHandler).get();
        } catch (Exception e) {
            e.printStackTrace();
            handlers.remove(wsTopic);
            fail(getLangValue("websocket.connect.error").formatted(e.getMessage()));
        }

        return null;
    }

    /**
     * Метод для осуществления подписки на топик
     *
     * @param wsTopic название топика
     */
    public void subscribe(WsTopic wsTopic) {
        subscribe(wsTopic, Object.class, null);
    }

    /**
     * Метод для осуществления подписки на топик
     *
     * @param wsTopic название топика
     * @param token   Bearer токен
     */
    public void subscribe(WsTopic wsTopic, String token) {
        subscribe(wsTopic, Object.class, token);
    }

    /**
     * Метод для осуществления подписки на топик
     *
     * @param wsTopic название топика
     * @param clazz   тип для возвращаемого списка
     */
    public <T> void subscribe(WsTopic wsTopic, Class<T> clazz) {
        subscribe(wsTopic, clazz, null);
    }

    /**
     * Метод для осуществления подписки на топик
     *
     * @param wsTopic название топика
     * @param clazz   тип для возвращаемого списка
     * @param token   Bearer токен
     */
    @Step("getLangValue:websocket.step.subscribe")
    public <T> void subscribe(WsTopic wsTopic, Class<T> clazz, String token) {
        WsStompSessionHandler<T> sessionHandler = createHandler(wsTopic, clazz);
        sessionHandler.setSession(connect(wsTopic, sessionHandler, token));

        try {
            sessionHandler.subscribe(wsTopic);
            log.info(getLangValue("websocket.connect.to.topic"), wsTopic.getTopic());
        } catch (Exception ex) {
            handlers.remove(wsTopic);

            try {
                sessionHandler.disconnect(wsTopic);
            } catch (RuntimeException closeError) {
                ex.addSuppressed(closeError);
            }

            ex.printStackTrace();
        }
    }

    /**
     * Метод для осуществления отписки от топика и получения результата
     *
     * @param wsTopic название топика
     * @return Возвращается список полученных сообщений во время подписки. Возвращаемый тип - Class<T> clazz,
     * который был передан при осуществлении подписки либо String
     */
    @Step("getLangValue:websocket.step.unsubscribe.and.get.results")
    public List unsubscribeAndGetResults(WsTopic wsTopic) {
        if (!handlers.containsKey(wsTopic)) {
            fail(getLangValue("websocket.unsubscribe.no.topic.error").formatted(wsTopic.getTopic()));
        }

        WsStompSessionHandler handler = handlers.remove(wsTopic);

        try {
            if (Objects.nonNull(handler.getException())) {
                fail(getLangValue("websocket.read.error").formatted(wsTopic.getTopic(), handler.getException().getMessage()));
            }

            attachResultsToAllure(wsTopic.getTopic(), handler.getFormattedResults());

            return handler.getResults();
        } finally {
            handler.disconnect(wsTopic);
        }
    }

    /**
     * Метод для осуществления отписки от топика при получении сообщения
     * При неполучении сообщения в течение времени по умолчанию тест будет провален
     *
     * @param wsTopic название топика
     * @return В случае нахождения сообщений возвращается список Class<T> clazz
     */
    public List unsubscribeWhenGetMessage(WsTopic wsTopic) {
        return unsubscribeWhenGetResults(wsTopic, DEFAULT_WAITING_TIME, false);
    }

    /**
     * Метод для осуществления отписки от топика при получении сообщения
     * При неполучении сообщения в течение waitingTime (мс) тест будет провален
     *
     * @param wsTopic название топика
     * @param waitingTime максимальное время ожидания сообщения(мс)
     * @return В случае нахождения сообщений возвращается список Class<T> clazz
     */
    public List unsubscribeWhenGetMessage(WsTopic wsTopic, long waitingTime) {
        return unsubscribeWhenGetResults(wsTopic, waitingTime, false);
    }

    /**
     * Метод для осуществления отписки от топика при получении сообщения
     * При неполучении сообщения в течение времени по умолчанию тест не будет провален
     *
     * @param wsTopic название топика
     * @return В случае нахождения сообщений возвращается список Class<T> clazz
     */
    public List unsubscribeWhenGetMessageWithEmptyResult(WsTopic wsTopic) {
        return unsubscribeWhenGetResults(wsTopic, DEFAULT_WAITING_TIME, true);
    }

    /**
     * Метод для осуществления отписки от топика при получении сообщения
     * При неполучении сообщения в течение waitingTime (мс) тест не будет провален
     *
     * @param wsTopic название топика
     * @param waitingTime максимальное время ожидания сообщения(мс)
     * @return В случае нахождения сообщений возвращается список Class<T> clazz
     */
    public List unsubscribeWhenGetMessageWithEmptyResult(WsTopic wsTopic, long waitingTime) {
        return unsubscribeWhenGetResults(wsTopic, waitingTime, true);
    }

    @Step("getLangValue:websocket.step.unsubscribe.and.get.results")
    private List unsubscribeWhenGetResults(WsTopic wsTopic, long waitingTime, boolean withEmptyResult) {
        if (!handlers.containsKey(wsTopic)) {
            fail(getLangValue("websocket.unsubscribe.no.topic.error").formatted(wsTopic.getTopic()));
        }

        WsStompSessionHandler handler = handlers.remove(wsTopic);
        long startTime = System.currentTimeMillis();
        List results;

        try {
            do {
                waitInMillis(1);

                if (Objects.nonNull(handler.getException())) {
                    fail(getLangValue("websocket.read.error").formatted(wsTopic.getTopic(), handler.getException().getMessage()));
                }

                results = handler.getResults();
            } while (System.currentTimeMillis() - startTime < waitingTime && results.isEmpty());

            attachResultsToAllure(wsTopic.getTopic(), handler.getFormattedResults());

            if (results.isEmpty() && !withEmptyResult) {
                fail(getLangValue("websocket.no.records.while.subscribe").formatted(wsTopic.getTopic()));
            }

            return results;
        } finally {
            handler.disconnect(wsTopic);
        }
    }

    /**
     * Метод для осуществления отписки от топика, если подписка найдена
     *
     * @param wsTopic название топика
     */
    public void unsubscribe(WsTopic wsTopic) {
        if (handlers.containsKey(wsTopic)) {
            WsStompSessionHandler handler = handlers.remove(wsTopic);
            handler.disconnect(wsTopic);
        }
    }

    private <T> WsStompSessionHandler<T> createHandler(WsTopic wsTopic, Class<T> clazz) {
        if (handlers.containsKey(wsTopic)) {
            fail(getLangValue("websocket.subscribe.already.exist").formatted(wsTopic.getTopic()));
        }

        handlers.put(wsTopic, new WsStompSessionHandler<T>(clazz));

        return handlers.get(wsTopic);
    }

    @Deprecated
    private void rewriteStepName(WsTopic wsTopic) {
        getLifecycle().updateStep(getLifecycle().getCurrentTestCaseOrStep().get(),
                step -> step.setName(step.getName().replaceAll("%wsTopic%", wsTopic.getTopic())));
    }

    private static void waitInMillis(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            e.printStackTrace();
        }
    }

    // SockJsClient selects the InfoReceiver from its transports during construction.
    private static final class SockJsWebSocketTransport extends WebSocketTransport implements InfoReceiver {

        private final InfoReceiver infoReceiver;

        private SockJsWebSocketTransport(WebSocketClient webSocketClient) {
            super(webSocketClient);
            RestClient restClient = RestClient.builder()
                    .configureMessageConverters(converters -> converters.disableDefaults()
                            .withStringConverter(new StringHttpMessageConverter()))
                    .build();
            infoReceiver = new RestClientXhrTransport(restClient);
        }

        @Override
        public String executeInfoRequest(URI infoUrl, HttpHeaders headers) {
            return infoReceiver.executeInfoRequest(infoUrl, headers);
        }
    }
}
