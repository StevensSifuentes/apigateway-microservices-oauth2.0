package com.retotecnico.order_microservice.service;

import com.retotecnico.order_microservice.domain.Order;
import com.retotecnico.order_microservice.domain.OrderItem;
import com.retotecnico.order_microservice.domain.OrderStatus;
import com.retotecnico.order_microservice.domain.OrderStatusHistory;
import com.retotecnico.order_microservice.dto.*;
import com.retotecnico.order_microservice.exception.InsufficientStockException;
import com.retotecnico.order_microservice.exception.OrderCannotBeCancelledException;
import com.retotecnico.order_microservice.exception.OrderNotFoundException;
import com.retotecnico.order_microservice.exception.ProductNotAvailableException;
import com.retotecnico.order_microservice.repository.OrderItemRepository;
import com.retotecnico.order_microservice.repository.OrderRepository;
import com.retotecnico.order_microservice.repository.OrderStatusHistoryRepository;
import com.retotecnico.order_microservice.repository.OrderStatusRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Service
public class OrderServiceImpl implements OrderService {
    private static final Duration INVENTORY_TIMEOUT = Duration.ofSeconds(3);
    /** Estados en los que el pedido ya descontó stock y, por tanto, debe devolverlo al cancelarse. */
    private static final Set<String> ESTADOS_CON_STOCK_RESERVADO = Set.of("PENDING", "CONFIRMED");

    private final OrderRepository orderRepository;
    private final OrderItemRepository orderItemRepository;
    private final OrderStatusRepository orderStatusRepository;
    private final OrderStatusHistoryRepository historyRepository;
    private final TransactionalOperator transactionalOperator;
    private final WebClient inventarioClient;

    public OrderServiceImpl(OrderRepository orderRepository,
                            OrderItemRepository orderItemRepository,
                            OrderStatusRepository orderStatusRepository,
                            OrderStatusHistoryRepository historyRepository,
                            WebClient.Builder webClientBuilder,
                            TransactionalOperator transactionalOperator,
                            @Value("${inventory.base-url}") String inventoryBaseUrl) {
        this.orderRepository = orderRepository;
        this.orderItemRepository = orderItemRepository;
        this.orderStatusRepository = orderStatusRepository;
        this.historyRepository = historyRepository;
        this.transactionalOperator = transactionalOperator;
        this.inventarioClient = webClientBuilder.baseUrl(inventoryBaseUrl).build();
    }

    // ==========================================================
    // Creación de pedidos (saga orquestada con compensación)
    // ==========================================================

    public Mono<Order> crearPedido(CreateOrderRequest request, UUID userId, String userName) {
        if (request == null || request.items() == null || request.items().isEmpty()) {
            return Mono.error(new IllegalArgumentException("El pedido debe tener al menos un item."));
        }
        for (CreateOrderRequest.ItemRequest item : request.items()) {
            if (item.productId() == null || item.quantity() == null || item.quantity() <= 0) {
                return Mono.error(new IllegalArgumentException("Cada item requiere productId y una cantidad mayor a 0."));
            }
        }
        return crearPedidoConCompensacion(
                Flux.fromIterable(request.items()).map(i -> new ItemSolicitado(i.productId(), i.quantity())),
                userId, userName);
    }

    public Mono<Order> crearConPedidoExistente(CreateExistingOrderRequest request, UUID userId, String userName) {
        return orderRepository.findByIdAndUserId(request.orderId(), userId)
                .switchIfEmpty(Mono.error(new OrderNotFoundException(request.orderId())))
                .flatMap(order -> crearPedidoConCompensacion(
                        orderItemRepository.findByOrderId(order.getId())
                                .map(i -> new ItemSolicitado(i.getProductId(), i.getQuantity())),
                        userId, userName));
    }

    /**
     * Descuenta stock item por item (en secuencia) y luego persiste el pedido en una transacción local.
     * Si cualquier paso falla, devuelve a Inventario el stock que ya se había descontado y propaga el error.
     */
    private Mono<Order> crearPedidoConCompensacion(Flux<ItemSolicitado> items, UUID userId, String userName) {
        return Mono.defer(() -> {
            List<ItemSolicitado> stockDescontado = Collections.synchronizedList(new ArrayList<>());

            return items
                    .concatMap(item -> verificarProducto(item.productId(), item.quantity())
                            .flatMap(product -> reducirStockEnInventario(item.productId(), item.quantity())
                                    .then(Mono.fromRunnable(() -> stockDescontado.add(item)))
                                    .thenReturn(construirOrderItem(product, item.quantity()))))
                    .collectList()
                    .flatMap(orderItems -> guardarPedidoConItems(orderItems, userId, userName))
                    .onErrorResume(ex -> {
                        if (stockDescontado.isEmpty()) {
                            return Mono.error(ex);
                        }
                        log.warn("Fallo al crear el pedido ({}). Compensando stock de {} item(s).",
                                ex.getMessage(), stockDescontado.size());
                        return devolverStock(List.copyOf(stockDescontado)).then(Mono.error(ex));
                    });
        });
    }

    private OrderItem construirOrderItem(ProductDTO product, Integer cantidad) {
        OrderItem item = new OrderItem();
        item.setProductId(product.id());
        item.setProductName(product.name());
        item.setUnitPrice(product.price());
        item.setQuantity(cantidad);
        item.setSubtotal(product.price().multiply(BigDecimal.valueOf(cantidad)));
        return item;
    }

    private Mono<Order> guardarPedidoConItems(List<OrderItem> items, UUID userId, String userName) {
        BigDecimal total = items.stream()
                .map(OrderItem::getSubtotal)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        return orderStatusRepository.findByName("CONFIRMED")
                .switchIfEmpty(Mono.error(new IllegalStateException("Estado CONFIRMED no configurado.")))
                .flatMap(estadoInicial -> {
                    Order order = new Order();
                    order.setUserId(userId);
                    order.setUserName(userName);
                    order.setOrderDate(LocalDateTime.now());
                    order.setStatusId(estadoInicial.getId());
                    order.setTotal(total);

                    return orderRepository.save(order)
                            .flatMap(savedOrder -> guardarItems(savedOrder.getId(), items)
                                    .then(registrarHistorial(savedOrder.getId(), null, estadoInicial.getId()))
                                    .thenReturn(savedOrder));
                })
                .as(transactionalOperator::transactional);
    }

    private Mono<Void> guardarItems(UUID orderId, List<OrderItem> items) {
        items.forEach(item -> item.setOrderId(orderId));
        return orderItemRepository.saveAll(items).then();
    }

    // ==========================================================
    // Comunicación con Inventario
    // ==========================================================

    private Mono<ProductDTO> verificarProducto(UUID productId, Integer cantidadSolicitada) {
        return getCurrentToken()
                .flatMap(token -> inventarioClient.get()
                        .uri("/api/v1/products/{id}", productId)
                        .headers(headers -> headers.setBearerAuth(token))
                        .retrieve()
                        .onStatus(HttpStatusCode::is4xxClientError,
                                response -> Mono.error(new ProductNotAvailableException(productId, "Producto no encontrado.")))
                        .bodyToMono(ProductDTO.class)
                        .timeout(INVENTORY_TIMEOUT)
                        .flatMap(product -> {
                            if (!Boolean.TRUE.equals(product.status())) {
                                return Mono.error(new ProductNotAvailableException(productId, "Producto inactivo."));
                            }
                            if (product.stock() < cantidadSolicitada) {
                                return Mono.error(new InsufficientStockException(productId, cantidadSolicitada, product.stock()));
                            }
                            return Mono.just(product);
                        })
                );
    }

    private Mono<Void> reducirStockEnInventario(UUID productId, Integer cantidad) {
        return getCurrentToken()
                .flatMap(token -> inventarioClient.patch()
                        .uri("/api/v1/products/{id}/reduce-stock", productId)
                        .headers(headers -> headers.setBearerAuth(token))
                        .bodyValue(new ReduceStockRequest(cantidad))
                        .retrieve()
                        .onStatus(status -> status.isSameCodeAs(HttpStatus.NOT_FOUND),
                                response -> Mono.error(new ProductNotAvailableException(productId, "Producto no encontrado.")))
                        .onStatus(HttpStatusCode::is4xxClientError,
                                response -> Mono.error(new InsufficientStockException(productId, cantidad, 0)))
                        .bodyToMono(Void.class)
                        .timeout(INVENTORY_TIMEOUT));
    }

    private Mono<Void> restaurarStockEnInventario(UUID productId, Integer cantidad) {
        return getCurrentToken()
                .flatMap(token -> inventarioClient.patch()
                        .uri("/api/v1/products/{id}/restore-stock", productId)
                        .headers(headers -> headers.setBearerAuth(token))
                        .bodyValue(new ReduceStockRequest(cantidad))
                        .retrieve()
                        .bodyToMono(Void.class)
                        .timeout(INVENTORY_TIMEOUT));
    }

    /**
     * Devuelve stock a Inventario. Es "best effort": si un item no se puede restaurar se registra
     * en el log (para reconciliación manual) y se continúa con el resto, sin ocultar el error original.
     */
    private Mono<Void> devolverStock(List<ItemSolicitado> items) {
        return Flux.fromIterable(items)
                .concatMap(item -> restaurarStockEnInventario(item.productId(), item.quantity())
                        .onErrorResume(e -> {
                            log.error("No se pudo restaurar stock: producto={} cantidad={} causa={}",
                                    item.productId(), item.quantity(), e.getMessage());
                            return Mono.empty();
                        }))
                .then();
    }

    private Mono<String> getCurrentToken() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .cast(JwtAuthenticationToken.class)
                .map(auth -> auth.getToken().getTokenValue());
    }

    // ==========================================================
    // Consultas
    // ==========================================================

    public Mono<Order> findByIdAndUserId(UUID id, UUID userId) {
        return orderRepository.findByIdAndUserId(id, userId)
                .switchIfEmpty(Mono.error(new OrderNotFoundException(id)));
    }

    public Flux<OrderResponse> findByUserId(UUID userId) {
        return orderStatusRepository.findAll()
                .collectMap(OrderStatus::getId, OrderStatus::getName)
                .flatMapMany(estados -> orderRepository.findByUserId(userId)
                        .map(order -> new OrderResponse(
                                order.getId(),
                                order.getUserId(),
                                order.getUserName(),
                                order.getStatusId(),
                                estados.getOrDefault(order.getStatusId(), "UNKNOWN"),
                                order.getOrderDate(),
                                order.getTotal()
                        )));
    }

    public Flux<OrderStatusHistory> getHistorial(UUID orderId, UUID userId) {
        return orderRepository.findByIdAndUserId(orderId, userId)
                .switchIfEmpty(Mono.error(new OrderNotFoundException(orderId)))
                .flatMapMany(order -> historyRepository.findByOrderIdOrderByChangedAtAsc(orderId));
    }

    // ==========================================================
    // Cancelación
    // ==========================================================

    /**
     * Cambia el estado a CANCELLED (transacción local) y después devuelve el stock a Inventario.
     * Se cambia el estado primero para que un reintento del cliente no devuelva el stock dos veces:
     * el segundo intento falla con "ya está cancelado".
     */
    public Mono<Order> cancelar(UUID orderId, UUID userId) {
        return orderRepository.findByIdAndUserId(orderId, userId)
                .switchIfEmpty(Mono.error(new OrderNotFoundException(orderId)))
                .flatMap(order ->
                        orderStatusRepository.findById(order.getStatusId())
                                .flatMap(estadoActual -> {
                                    if (estadoActual.getName().equals("DELIVERED")) {
                                        return Mono.error(new OrderCannotBeCancelledException(orderId, "El pedido ya fue entregado."));
                                    }
                                    if (estadoActual.getName().equals("CANCELLED")) {
                                        return Mono.error(new OrderCannotBeCancelledException(orderId, "El pedido ya está cancelado."));
                                    }
                                    boolean devolver = ESTADOS_CON_STOCK_RESERVADO.contains(estadoActual.getName());
                                    return cambiarEstado(order, "CANCELLED")
                                            .as(transactionalOperator::transactional)
                                            .flatMap(cancelado -> devolver
                                                    ? devolverStockDelPedido(cancelado.getId()).thenReturn(cancelado)
                                                    : Mono.just(cancelado));
                                })
                );
    }

    private Mono<Void> devolverStockDelPedido(UUID orderId) {
        return orderItemRepository.findByOrderId(orderId)
                .map(i -> new ItemSolicitado(i.getProductId(), i.getQuantity()))
                .collectList()
                .flatMap(this::devolverStock);
    }

    private Mono<Order> cambiarEstado(Order order, String nuevoEstadoNombre) {
        return orderStatusRepository.findByName(nuevoEstadoNombre)
                .switchIfEmpty(Mono.error(new IllegalStateException("Estado no válido: " + nuevoEstadoNombre)))
                .flatMap(nuevoEstado -> {
                    Integer estadoAnteriorId = order.getStatusId();
                    order.setStatusId(nuevoEstado.getId());

                    return orderRepository.save(order)
                            .flatMap(savedOrder -> registrarHistorial(savedOrder.getId(), estadoAnteriorId, nuevoEstado.getId())
                                    .thenReturn(savedOrder));
                });
    }

    private Mono<OrderStatusHistory> registrarHistorial(UUID orderId, Integer statusAnteriorId, Integer statusNuevoId) {
        OrderStatusHistory history = new OrderStatusHistory();
        history.setOrderId(orderId);
        history.setPreviusStatusId(statusAnteriorId);
        history.setNewStatusId(statusNuevoId);
        history.setChangedAt(LocalDateTime.now());
        return historyRepository.save(history);
    }

    private record ItemSolicitado(UUID productId, Integer quantity) {}
}
