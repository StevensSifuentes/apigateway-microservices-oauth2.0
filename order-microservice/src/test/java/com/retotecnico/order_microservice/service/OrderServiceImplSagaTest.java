package com.retotecnico.order_microservice.service;

import com.retotecnico.order_microservice.domain.Order;
import com.retotecnico.order_microservice.domain.OrderItem;
import com.retotecnico.order_microservice.domain.OrderStatus;
import com.retotecnico.order_microservice.domain.OrderStatusHistory;
import com.retotecnico.order_microservice.dto.CreateOrderRequest;
import com.retotecnico.order_microservice.dto.ProductDTO;
import com.retotecnico.order_microservice.exception.InsufficientStockException;
import com.retotecnico.order_microservice.repository.OrderItemRepository;
import com.retotecnico.order_microservice.repository.OrderRepository;
import com.retotecnico.order_microservice.repository.OrderStatusHistoryRepository;
import com.retotecnico.order_microservice.repository.OrderStatusRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Pruebas de consistencia entre Pedidos e Inventario: compensación de stock cuando la creación
 * del pedido falla a mitad de camino, devolución de stock al cancelar y nombre del estado en el listado.
 */
@ExtendWith(MockitoExtension.class)
class OrderServiceImplSagaTest {

    private static final String GET_PRODUCT = "/api/v1/products/{id}";
    private static final String REDUCE = "/api/v1/products/{id}/reduce-stock";
    private static final String RESTORE = "/api/v1/products/{id}/restore-stock";

    @Mock private OrderRepository orderRepository;
    @Mock private OrderItemRepository orderItemRepository;
    @Mock private OrderStatusRepository orderStatusRepository;
    @Mock private OrderStatusHistoryRepository historyRepository;

    private WebClient.RequestHeadersUriSpec<?> getUriSpec;
    private WebClient.RequestBodyUriSpec patchUriSpec;
    private OrderServiceImpl orderService;

    private final UUID userId = UUID.randomUUID();
    private final UUID product1 = UUID.randomUUID();
    private final UUID product2 = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        WebClient webClient = mock(WebClient.class);
        WebClient.Builder builder = mock(WebClient.Builder.class);
        when(builder.baseUrl(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(webClient);

        getUriSpec = mock(WebClient.RequestHeadersUriSpec.class);
        patchUriSpec = mock(WebClient.RequestBodyUriSpec.class);
        lenient().doReturn(getUriSpec).when(webClient).get();
        lenient().when(webClient.patch()).thenReturn(patchUriSpec);

        TransactionalOperator tx = mock(TransactionalOperator.class);
        lenient().when(tx.transactional(any(Mono.class))).thenAnswer(inv -> inv.getArgument(0));

        orderService = new OrderServiceImpl(orderRepository, orderItemRepository, orderStatusRepository,
                historyRepository, builder, tx, "http://inventario-test:8080");
    }

    // ------------------------------------------------------------------ helpers

    private JwtAuthenticationToken jwtAuth() {
        Jwt jwt = Jwt.withTokenValue("fake-token")
                .header("alg", "none")
                .claim("sub", userId.toString())
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300))
                .build();
        return new JwtAuthenticationToken(jwt);
    }

    private <T> Mono<T> conUsuario(Mono<T> mono) {
        return mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(jwtAuth()));
    }

    private void mockGetProducto(ProductDTO product) {
        WebClient.RequestHeadersSpec<?> headersSpec = mock(WebClient.RequestHeadersSpec.class);
        WebClient.ResponseSpec responseSpec = mock(WebClient.ResponseSpec.class);
        doReturn(headersSpec).when(getUriSpec).uri(eq(GET_PRODUCT), eq(product.id()));
        doReturn(headersSpec).when(headersSpec).headers(any());
        when(headersSpec.retrieve()).thenReturn(responseSpec);
        when(responseSpec.onStatus(any(), any())).thenReturn(responseSpec);
        when(responseSpec.bodyToMono(ProductDTO.class)).thenReturn(Mono.just(product));
    }

    /** Simula un PATCH a Inventario (reduce/restore) que responde con el resultado dado. */
    private void mockPatch(String path, UUID productId, Mono<Void> resultado) {
        WebClient.RequestBodySpec bodySpec = mock(WebClient.RequestBodySpec.class);
        WebClient.RequestHeadersSpec<?> headersSpec = mock(WebClient.RequestHeadersSpec.class);
        WebClient.ResponseSpec responseSpec = mock(WebClient.ResponseSpec.class);
        when(patchUriSpec.uri(eq(path), eq(productId))).thenReturn(bodySpec);
        when(bodySpec.headers(any())).thenReturn(bodySpec);
        doReturn(headersSpec).when(bodySpec).bodyValue(any());
        when(headersSpec.retrieve()).thenReturn(responseSpec);
        lenient().when(responseSpec.onStatus(any(), any())).thenReturn(responseSpec);
        when(responseSpec.bodyToMono(Void.class)).thenReturn(resultado);
    }

    private OrderStatus estado(int id, String name) {
        OrderStatus s = new OrderStatus();
        s.setId(id);
        s.setName(name);
        return s;
    }

    private OrderItem item(UUID productId, int quantity) {
        OrderItem i = new OrderItem();
        i.setProductId(productId);
        i.setQuantity(quantity);
        return i;
    }

    private CreateOrderRequest pedidoDeDosItems() {
        return new CreateOrderRequest(List.of(
                new CreateOrderRequest.ItemRequest(product1, 2),
                new CreateOrderRequest.ItemRequest(product2, 1)));
    }

    // ------------------------------------------------------------------ tests

    @Test
    @DisplayName("si falla el descuento de stock del 2.º item, se devuelve el stock del 1.º y no se guarda el pedido")
    void crearPedido_compensaSiFallaUnItem() {
        mockGetProducto(new ProductDTO(product1, "Mouse", BigDecimal.TEN, 10, true));
        mockGetProducto(new ProductDTO(product2, "Teclado", BigDecimal.ONE, 10, true));
        mockPatch(REDUCE, product1, Mono.empty());
        mockPatch(REDUCE, product2, Mono.error(new InsufficientStockException(product2, 1, 0)));
        mockPatch(RESTORE, product1, Mono.empty());

        StepVerifier.create(conUsuario(orderService.crearPedido(pedidoDeDosItems(), userId, "u")))
                .expectError(InsufficientStockException.class)
                .verify();

        verify(patchUriSpec).uri(eq(RESTORE), eq(product1));
        verify(patchUriSpec, never()).uri(eq(RESTORE), eq(product2));
        verify(orderRepository, never()).save(any());
    }

    @Test
    @DisplayName("si falla el guardado del pedido, se devuelve el stock de todos los items")
    void crearPedido_compensaSiFallaLaPersistencia() {
        mockGetProducto(new ProductDTO(product1, "Mouse", BigDecimal.TEN, 10, true));
        mockGetProducto(new ProductDTO(product2, "Teclado", BigDecimal.ONE, 10, true));
        mockPatch(REDUCE, product1, Mono.empty());
        mockPatch(REDUCE, product2, Mono.empty());
        mockPatch(RESTORE, product1, Mono.empty());
        mockPatch(RESTORE, product2, Mono.empty());

        when(orderStatusRepository.findByName("CONFIRMED")).thenReturn(Mono.just(estado(2, "CONFIRMED")));
        when(orderRepository.save(any(Order.class))).thenReturn(Mono.error(new RuntimeException("BD caída")));

        StepVerifier.create(conUsuario(orderService.crearPedido(pedidoDeDosItems(), userId, "u")))
                .expectErrorMessage("BD caída")
                .verify();

        verify(patchUriSpec).uri(eq(RESTORE), eq(product1));
        verify(patchUriSpec).uri(eq(RESTORE), eq(product2));
    }

    @Test
    @DisplayName("un error al compensar no oculta el error original")
    void crearPedido_errorEnCompensacionNoOcultaErrorOriginal() {
        mockGetProducto(new ProductDTO(product1, "Mouse", BigDecimal.TEN, 10, true));
        mockGetProducto(new ProductDTO(product2, "Teclado", BigDecimal.ONE, 10, true));
        mockPatch(REDUCE, product1, Mono.empty());
        mockPatch(REDUCE, product2, Mono.error(new InsufficientStockException(product2, 1, 0)));
        mockPatch(RESTORE, product1, Mono.error(new RuntimeException("Inventario caído")));

        StepVerifier.create(conUsuario(orderService.crearPedido(pedidoDeDosItems(), userId, "u")))
                .expectError(InsufficientStockException.class)
                .verify();
    }

    @Test
    @DisplayName("un pedido sin items se rechaza sin llamar a Inventario")
    void crearPedido_sinItems() {
        StepVerifier.create(conUsuario(orderService.crearPedido(new CreateOrderRequest(List.of()), userId, "u")))
                .expectError(IllegalArgumentException.class)
                .verify();
        verify(orderRepository, never()).save(any());
    }

    @Test
    @DisplayName("cancelar un pedido CONFIRMED cambia el estado y devuelve el stock de sus items")
    void cancelar_devuelveStock() {
        UUID orderId = UUID.randomUUID();
        Order order = new Order();
        order.setId(orderId);
        order.setUserId(userId);
        order.setStatusId(2);

        when(orderRepository.findByIdAndUserId(orderId, userId)).thenReturn(Mono.just(order));
        when(orderStatusRepository.findById(2)).thenReturn(Mono.just(estado(2, "CONFIRMED")));
        when(orderStatusRepository.findByName("CANCELLED")).thenReturn(Mono.just(estado(3, "CANCELLED")));
        when(orderRepository.save(any(Order.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(historyRepository.save(any(OrderStatusHistory.class))).thenReturn(Mono.just(new OrderStatusHistory()));
        when(orderItemRepository.findByOrderId(orderId)).thenReturn(Flux.just(item(product1, 2), item(product2, 1)));
        mockPatch(RESTORE, product1, Mono.empty());
        mockPatch(RESTORE, product2, Mono.empty());

        StepVerifier.create(conUsuario(orderService.cancelar(orderId, userId)))
                .expectNextMatches(o -> o.getStatusId() == 3)
                .verifyComplete();

        verify(patchUriSpec).uri(eq(RESTORE), eq(product1));
        verify(patchUriSpec).uri(eq(RESTORE), eq(product2));
    }

    @Test
    @DisplayName("el listado de pedidos incluye el nombre del estado")
    void findByUserId_incluyeNombreDeEstado() {
        Order order = new Order();
        order.setId(UUID.randomUUID());
        order.setUserId(userId);
        order.setStatusId(2);

        when(orderStatusRepository.findAll()).thenReturn(Flux.just(estado(1, "PENDING"), estado(2, "CONFIRMED")));
        when(orderRepository.findByUserId(userId)).thenReturn(Flux.just(order));

        StepVerifier.create(orderService.findByUserId(userId))
                .expectNextMatches(r -> "CONFIRMED".equals(r.statusName()))
                .verifyComplete();
    }
}
