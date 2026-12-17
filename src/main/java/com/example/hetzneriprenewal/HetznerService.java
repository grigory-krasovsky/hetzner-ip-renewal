package com.example.hetzneriprenewal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

@Service
public class HetznerService {

    private static final Logger log = LoggerFactory.getLogger(HetznerService.class);

    private static final Duration POLL_INTERVAL = Duration.ofSeconds(5);
    // Claude: если нужное состояние не наступило за это время, действие отправляется снова — запрос мог потеряться
    private static final Duration ACTION_REPEAT_INTERVAL = Duration.ofMinutes(1);
    private static final Duration STEP_TIMEOUT = Duration.ofMinutes(5);
    private static final DateTimeFormatter IP_NAME_SUFFIX = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    // Claude: метка запасных IP бота: по ней бот находит их и после перезапуска, а другие IP проекта не трогает
    private static final String SPARE_LABEL_KEY = "hetzner-ip-renewal";
    private static final String SPARE_LABEL_VALUE = "spare";
    /* Claude: Список IP запрашивается страницами по 10 — это несколько килобайт на ответ. Соединение с Hetzner
       замораживается, как только по нему прошло около 16 КБ (см. HetznerApi), а при подборе запасных IP бывает 20. */
    private static final int PAGE_SIZE = 10;
    // Claude: код ошибки Hetzner (HTTP 403), когда в проекте больше нельзя создать IP
    private static final String LIMIT_EXCEEDED = "resource_limit_exceeded";

    private final HetznerApi api;
    private final BlockedIps blockedIps;
    private final IpJournal journal;
    private final long serverId;
    private final Duration shutdownTimeout;
    private final int maxIpAttempts;
    /* Claude: Смена IP и подбор запасного идут в разных потоках. Подбор не должен создавать и удалять IP, пока смена
       отвязывает и привязывает IP сервера. Блокировка честная: смена, которая её ждёт, получает её после текущего
       шага подбора, а не после всего подбора. */
    private final ReentrantLock ipLock = new ReentrantLock(true);

    public HetznerService(HetznerApi api, BlockedIps blockedIps, IpJournal journal, HetznerProperties hetzner, RenewalProperties renewal) {
        this.api = api;
        this.blockedIps = blockedIps;
        this.journal = journal;
        this.serverId = hetzner.serverId();
        this.shutdownTimeout = renewal.shutdownTimeout();
        this.maxIpAttempts = renewal.maxIpAttempts();
    }

    public ServerInfo getServer() {
        return ServerInfo.from(api.get("servers/" + serverId).path("server"));
    }

    /* Claude: Меняет основной IPv4 сервера. Если есть запасной IP, к выключенному серверу привязывается он, и сервер
       выключен около минуты. Если запасного нет или он не привязался, новый IP подбирается, пока сервер выключен,
       как при смене вручную, — это несколько минут. Старый IP попадает в список заблокированных: удалённый IP
       Hetzner возвращает в пул и может выдать снова. Каждый шаг ждёт завершения действия Hetzner и проверяет
       состояние сервера или IP: ответ на запрос может потеряться в сети. */
    public Rotation rotateIp() {
        ipLock.lock();
        try {
            return rotateLocked();
        } finally {
            ipLock.unlock();
        }
    }

    private Rotation rotateLocked() {
        ServerInfo server = getServer();
        if (server.ipv4Id() == null) {
            throw new IllegalStateException("У сервера нет основного IPv4");
        }
        long oldIpId = server.ipv4Id();
        String oldIp = server.ipv4();
        blockedIps.add(oldIp);
        boolean autoDelete = autoDelete(oldIpId);
        Optional<PrimaryIp> spare = findSpare();

        Rotation rotation;
        try {
            powerOff();
            log.info("Отвязываю старый IP {}", oldIp);
            require("Отвязка старого IP", () -> !isAssigned(oldIpId),
                    () -> api.post("primary_ips/%d/actions/unassign".formatted(oldIpId), null));
            rotation = spare.flatMap(this::assignSpare)
                    .orElseGet(() -> createFreshIp(server.name(), autoDelete, oldIpId, oldIp));
        } catch (RuntimeException e) {
            try {
                powerOn();
            } catch (RuntimeException powerOnError) {
                e.addSuppressed(powerOnError);
            }
            throw e;
        }
        deleteIp(oldIpId, oldIp, "старый IP сервера");
        try {
            powerOn();
        } catch (RuntimeException e) {
            throw new IllegalStateException("IP сменён на %s, но сервер не включился: %s".formatted(rotation.ip(), e.getMessage()), e);
        }
        return rotation;
    }

    /* Claude: Держит запасные IP — непривязанные IPv4 с меткой бота в локации сервера, которых нет в списке
       заблокированных. Пока есть хоть один, новые не подбираются. Когда запасных нет, бот создаёт IP, пока не наберёт
       count свежих, — так подбор идёт раз в count смен. Hetzner сначала выдаёт IP из резерва — те, что проект уже
       держал, — и каждый подбор, удаляя их заново, похоже, продлевает им жизнь в резерве (см. IpJournal); редкие
       подборы дают им из него выпасть. Сервер при подборе работает. Отклонённые IP до конца подбора остаются
       непривязанными с той же меткой: иначе Hetzner сразу выдал бы их снова, а так после первого свежего IP выдаёт
       только свежие. По метке они находятся и после перезапуска бота. Если Hetzner упирается в лимит IP проекта,
       подбор заканчивается с теми запасными, что уже есть. Блокировка берётся на каждый шаг отдельно, чтобы смена IP
       ждала один шаг, а не весь подбор. Возвращает адреса запасных IP. */
    public List<String> ensureSpares(int count) {
        SparePick pick = new SparePick(count);
        try {
            while (true) {
                ipLock.lock();
                try {
                    Optional<List<String>> spares = pick.step();
                    if (spares.isPresent()) {
                        return spares.get();
                    }
                } finally {
                    ipLock.unlock();
                }
            }
        } finally {
            pick.finish();
        }
    }

    public void powerOn() {
        log.info("Включаю сервер");
        require("Включение сервера", () -> getServer().running(),
                () -> api.post("servers/%d/actions/poweron".formatted(serverId), null));
    }

    private void powerOff() {
        log.info("Выключаю сервер");
        if (converge("Штатное выключение", this::isOff,
                () -> api.post("servers/%d/actions/shutdown".formatted(serverId), null), shutdownTimeout)) {
            return;
        }
        log.warn("Сервер не выключился за {} с, выключаю принудительно", shutdownTimeout.toSeconds());
        require("Выключение сервера", this::isOff,
                () -> api.post("servers/%d/actions/poweroff".formatted(serverId), null));
    }

    // Claude: ошибка здесь смену не останавливает: без запасного IP она подберёт новый, как раньше
    private Optional<PrimaryIp> findSpare() {
        try {
            Optional<PrimaryIp> spare = unassignedSpares().stream().filter(ip -> !blockedIps.contains(ip.ip())).findFirst();
            if (spare.isEmpty()) {
                log.warn("Запасного IP нет — подберу новый, пока сервер выключен");
            }
            return spare;
        } catch (RuntimeException e) {
            log.warn("Не удалось найти запасной IP ({}) — подберу новый, пока сервер выключен", e.getMessage());
            return Optional.empty();
        }
    }

    // Claude: пустой результат — запасной IP не привязался, и смена подбирает новый IP, пока сервер выключен
    private Optional<Rotation> assignSpare(PrimaryIp spare) {
        log.info("Привязываю запасной IP {}", spare.ip());
        try {
            require("Привязка запасного IP " + spare.ip(), () -> Objects.equals(getServer().ipv4Id(), spare.id()),
                    () -> assign(spare.id()));
        } catch (RuntimeException e) {
            log.error("Не удалось привязать запасной IP {} ({}) — подбираю новый", spare.ip(), e.getMessage());
            return Optional.empty();
        }
        log.info("Привязан запасной IP {}", spare.ip());
        journal.assigned(spare.ip());
        return Optional.of(new Rotation(spare.ip(), List.of(), true));
    }

    /* Claude: Состояние одного подбора запасных IP между шагами. Каждый шаг заново читает список IP с меткой бота:
       между шагами смена IP могла забрать запасной, а после перезапуска бота подбор продолжается с тем, что есть. */
    private final class SparePick {

        private final int count;
        private int created;
        private SpareTemplate template;
        private IpJournal.Walk walk;
        // Claude: false — первый шаг: если хоть один запасной уже есть, подбирать не нужно
        private boolean refilling;

        private SparePick(int count) {
            this.count = count;
        }

        /* Claude: Один шаг. Если запасных хватает, удаляет отклонённые и возвращает запасные, иначе создаёт ещё один
           IP. Пустой результат — нужен следующий шаг. */
        private Optional<List<String>> step() {
            List<PrimaryIp> spares = unassignedSpares();
            List<PrimaryIp> rejected = spares.stream().filter(ip -> blockedIps.contains(ip.ip())).toList();
            List<String> fresh = spares.stream().map(PrimaryIp::ip).filter(ip -> !blockedIps.contains(ip)).toList();
            Optional<List<String>> result;
            try {
                result = decide(rejected, fresh);
            } catch (RuntimeException e) {
                // Claude: при ошибке отклонённые тоже удаляются — иначе они копились бы и упёрлись в лимит IP проекта
                deleteRejected(rejected);
                throw e;
            }
            if (result.isPresent()) {
                deleteRejected(rejected);
            }
            return result;
        }

        private Optional<List<String>> decide(List<PrimaryIp> rejected, List<String> fresh) {
            if (fresh.size() >= (refilling ? count : 1)) {
                return Optional.of(fresh);
            }
            refilling = true;
            // Claude: отклонённые считаются и по списку: после перезапуска бота подбор продолжается с ними
            if (rejected.size() >= maxIpAttempts || created >= maxIpAttempts + count) {
                if (fresh.isEmpty()) {
                    throw new IpPoolExhaustedException(rejected.size(), rejected);
                }
                log.warn("Hetzner {} раз выдал IP, от которых бот уже уходил, — заканчиваю подбор, запасных IP {} из {}",
                        rejected.size(), fresh.size(), count);
                return Optional.of(fresh);
            }
            if (template == null) {
                template = spareTemplate();
            }
            if (walk == null) {
                walk = journal.startWalk("Подбор запасных IP");
            }
            PrimaryIp ip;
            try {
                // Claude: имя IP уникально в проекте, а попытки могут уложиться в одну секунду
                ip = createSpare(created == 0 ? template.name() : template.name() + "-" + (created + 1), template);
            } catch (HetznerApi.ApiException e) {
                if (!LIMIT_EXCEEDED.equals(e.code())) {
                    throw e;
                }
                if (fresh.isEmpty()) {
                    throw new IpPoolExhaustedException(rejected, e);
                }
                log.warn("Hetzner упёрся в лимит IP проекта — заканчиваю подбор, запасных IP {} из {}", fresh.size(), count);
                return Optional.of(fresh);
            }
            created++;
            boolean blocked = blockedIps.contains(ip.ip());
            walk.issued(ip.ip(), blocked, "запасной");
            if (blocked) {
                log.warn("Hetzner выдал IP {}, от которого бот уже уходил, — держу его и прошу другой запасной", ip.ip());
            } else {
                log.info("Подобран запасной IP {} ({} из {})", ip.ip(), fresh.size() + 1, count);
            }
            return Optional.empty();
        }

        private void deleteRejected(List<PrimaryIp> rejected) {
            rejected.forEach(ip -> deleteIp(ip.id(), ip.ip(), "отклонён при подборе запасных IP"));
        }

        private void finish() {
            if (walk != null) {
                walk.finish();
            }
        }

    }

    private SpareTemplate spareTemplate() {
        ServerInfo server = getServer();
        if (server.location() == null) {
            throw new IllegalStateException("Hetzner не сообщил локацию сервера — не знаю, где создавать запасной IP");
        }
        // Claude: auto_delete как у текущего IP: после смены запасной станет основным
        boolean autoDelete = server.ipv4Id() != null && autoDelete(server.ipv4Id());
        return new SpareTemplate(server.name() + "-spare-" + LocalDateTime.now().format(IP_NAME_SUFFIX), server.location(), autoDelete);
    }

    private PrimaryIp createSpare(String name, SpareTemplate template) {
        JsonNode created = create(name, Map.of(
                "location", template.location(),
                "auto_delete", template.autoDelete(),
                "labels", Map.of(SPARE_LABEL_KEY, SPARE_LABEL_VALUE)));
        return new PrimaryIp(created.path("id").asLong(), created.path("ip").asText());
    }

    /* Claude: Непривязанные IPv4 с меткой бота. Метка и тип проверяются и здесь: если Hetzner не применит фильтр,
       запасным нельзя счесть чужой IP проекта — а их тут есть. Привязанный IP с меткой — это текущий IP сервера,
       взятый из запасных. */
    private List<PrimaryIp> unassignedSpares() {
        String selector = URLEncoder.encode(SPARE_LABEL_KEY + "=" + SPARE_LABEL_VALUE, StandardCharsets.UTF_8);
        List<PrimaryIp> spares = new ArrayList<>();
        for (int page = 1; page > 0; ) {
            JsonNode response = api.get("primary_ips?label_selector=%s&per_page=%d&page=%d".formatted(selector, PAGE_SIZE, page));
            for (JsonNode ip : response.path("primary_ips")) {
                if ("ipv4".equals(ip.path("type").asText())
                        && SPARE_LABEL_VALUE.equals(ip.path("labels").path(SPARE_LABEL_KEY).asText())
                        && !ip.hasNonNull("assignee_id")) {
                    spares.add(new PrimaryIp(ip.path("id").asLong(), ip.path("ip").asText()));
                }
            }
            // Claude: next_page — null на последней странице; проверка «больше текущей» не даст зациклиться
            int next = response.path("meta").path("pagination").path("next_page").asInt(0);
            page = next > page ? next : 0;
        }
        return spares;
    }

    /* Claude: Создаёт привязанный IP, пока Hetzner не выдаст такой, которого нет в списке заблокированных.
       Отклонённый IP отвязывается, но не удаляется до конца смены: иначе Hetzner сразу выдал бы его снова.
       В конце, удачном или нет, отклонённые IP удаляются. */
    private Rotation createFreshIp(String serverName, boolean autoDelete, long oldIpId, String oldIp) {
        String baseName = serverName + "-ipv4-" + LocalDateTime.now().format(IP_NAME_SUFFIX);
        List<PrimaryIp> rejected = new ArrayList<>();
        IpJournal.Walk walk = journal.startWalk("Смена IP");
        try {
            for (int attempt = 1; ; attempt++) {
                // Claude: имя IP уникально в проекте, а попытки могут уложиться в одну секунду
                String name = attempt == 1 ? baseName : baseName + "-" + attempt;
                JsonNode created = create(name, Map.of("assignee_id", serverId, "auto_delete", autoDelete));
                long id = created.path("id").asLong();
                String ip = created.path("ip").asText();
                boolean blocked = blockedIps.contains(ip);
                walk.issued(ip, blocked, "привязан к серверу");
                // Claude: привязывает IP само создание, здесь только проверка
                require("Привязка нового IP", () -> Objects.equals(getServer().ipv4Id(), id), MissingNode::getInstance);
                if (!blocked) {
                    log.info("Создан и привязан новый IP {}", ip);
                    return new Rotation(ip, rejected.stream().map(PrimaryIp::ip).toList(), false);
                }
                log.warn("Hetzner выдал IP {}, от которого бот уже уходил, — отвязываю и прошу другой", ip);
                require("Отвязка заблокированного IP " + ip, () -> !isAssigned(id),
                        () -> api.post("primary_ips/%d/actions/unassign".formatted(id), null));
                // Claude: в список только после отвязки — привязанный IP удалился бы вместе с привязкой, и сервер остался бы без IP
                rejected.add(new PrimaryIp(id, ip));
                if (attempt >= maxIpAttempts) {
                    throw new IpPoolExhaustedException(attempt, rejected);
                }
            }
        } catch (RuntimeException e) {
            log.error("Не удалось создать и привязать новый IP ({}), привязываю обратно старый {}", e.getMessage(), oldIp);
            try {
                require("Привязка старого IP", () -> Objects.equals(getServer().ipv4Id(), oldIpId), () -> assign(oldIpId));
            } catch (RuntimeException assignError) {
                e.addSuppressed(assignError);
            }
            throw e;
        } finally {
            walk.finish();
            rejected.forEach(ip -> deleteIp(ip.id(), ip.ip(), "отклонён при смене IP"));
        }
    }

    /* Claude: Создаёт IPv4: с assignee_id — сразу привязанный к серверу, с location — непривязанный.
       Если ответ на создание потерялся в сети, IP мог всё же создаться — тогда он находится по имени. */
    private JsonNode create(String name, Map<String, Object> fields) {
        Map<String, Object> request = new HashMap<>(fields);
        request.put("name", name);
        request.put("type", "ipv4");
        request.put("assignee_type", "server");
        JsonNode response;
        try {
            response = api.post("primary_ips", request);
        } catch (UncheckedIOException e) {
            JsonNode found;
            try {
                found = api.get("primary_ips?name=" + URLEncoder.encode(name, StandardCharsets.UTF_8)).path("primary_ips").path(0);
            } catch (RuntimeException lookupError) {
                e.addSuppressed(lookupError);
                throw e;
            }
            if (found.isMissingNode()) {
                throw e;
            }
            log.warn("Ответ на создание IP потерялся, но IP {} создан", found.path("ip").asText());
            return found;
        }
        waitForAction(response.path("action"), Instant.now().plus(STEP_TIMEOUT));
        return response.path("primary_ip");
    }

    // Claude: reason — для журнала IP: почему IP удалён
    private void deleteIp(long id, String ip, String reason) {
        try {
            api.delete("primary_ips/" + id);
        } catch (RuntimeException e) {
            // Claude: not_found — повтор запроса после потерянного ответа: IP уже удалён первой попыткой
            boolean alreadyDeleted = e instanceof HetznerApi.ApiException apiError && "not_found".equals(apiError.code());
            if (!alreadyDeleted) {
                log.error("Не удалось удалить IP {} — удалите его вручную в консоли Hetzner", ip, e);
                return;
            }
        }
        log.info("IP {} удалён", ip);
        journal.deleted(ip, reason);
    }

    // Claude: Hetzner привязывает IP только к выключенному серверу
    private JsonNode assign(long ipId) {
        return api.post("primary_ips/%d/actions/assign".formatted(ipId), Map.of("assignee_id", serverId, "assignee_type", "server"));
    }

    private boolean autoDelete(long ipId) {
        return api.get("primary_ips/" + ipId).path("primary_ip").path("auto_delete").asBoolean();
    }

    private boolean isOff() {
        return "off".equals(getServer().status());
    }

    private boolean isAssigned(long ipId) {
        return api.get("primary_ips/" + ipId).path("primary_ip").hasNonNull("assignee_id");
    }

    private void require(String step, BooleanSupplier done, Supplier<JsonNode> action) {
        if (!converge(step, done, action, STEP_TIMEOUT)) {
            throw new IllegalStateException("%s: не получилось за %d мин — подробности в логе бота"
                    .formatted(step, STEP_TIMEOUT.toMinutes()));
        }
    }

    /* Claude: Отправляет действие Hetzner, ждёт его завершения и проверяет, что сервер или IP пришли в нужное
       состояние. Если не пришли, раз в минуту повторяет действие: ответ на запрос мог потеряться в сети.
       Ошибки сети и API до истечения срока только логируются. Возвращает false, если срок истёк. */
    private boolean converge(String step, BooleanSupplier done, Supplier<JsonNode> action, Duration timeout) {
        Instant deadline = Instant.now().plus(timeout);
        Instant nextAction = Instant.now();
        while (true) {
            try {
                if (done.getAsBoolean()) {
                    return true;
                }
                if (!Instant.now().isBefore(nextAction)) {
                    nextAction = Instant.now().plus(ACTION_REPEAT_INTERVAL);
                    waitForAction(action.get().path("action"), deadline);
                    continue;
                }
            } catch (RuntimeException e) {
                log.warn("{}: {}", step, e.getMessage());
            }
            if (Instant.now().isAfter(deadline)) {
                return false;
            }
            sleep();
        }
    }

    /* Claude: Состояние сервера или IP в API меняется раньше, чем завершается действие, а следующее действие
       до его завершения Hetzner отклоняет. Поэтому каждый шаг дожидается самого действия. */
    private void waitForAction(JsonNode action, Instant deadline) {
        if (!action.hasNonNull("id")) {
            return;
        }
        long id = action.path("id").asLong();
        String command = action.path("command").asText();
        JsonNode current = action;
        while ("running".equals(current.path("status").asText())) {
            if (Instant.now().isAfter(deadline)) {
                throw new IllegalStateException("Действие Hetzner %s не завершилось вовремя".formatted(command));
            }
            sleep();
            try {
                current = api.get("actions/" + id).path("action");
            } catch (UncheckedIOException e) {
                log.warn("Не удалось узнать, выполнено ли действие Hetzner {}: {}", command, e.getMessage());
            }
        }
        if (!"success".equals(current.path("status").asText())) {
            throw new IllegalStateException("Действие Hetzner %s завершилось с ошибкой: %s"
                    .formatted(command, current.path("error").path("message").asText()));
        }
    }

    private static void sleep() {
        try {
            Thread.sleep(POLL_INTERVAL.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Ожидание ответа Hetzner прервано", e);
        }
    }

    /* Claude: rejectedIps — IP, которые Hetzner выдал во время смены, но они уже были заблокированы;
       fromSpare — привязан запасной IP, подобранный заранее */
    public record Rotation(String ip, List<String> rejectedIps, boolean fromSpare) {

    }

    /* Claude: Бот не дошёл до свежего IP: Hetzner renewal.max-ip-attempts раз подряд выдал IP, от которых бот уже
       уходил, или упёрся в лимит IP проекта. Сразу повторять бесполезно: Hetzner сначала выдаёт IP, которые проект уже
       держал, а повторный подбор, удалив их снова, только продлит им жизнь в резерве. */
    public static class IpPoolExhaustedException extends IllegalStateException {

        private IpPoolExhaustedException(int attempts, List<PrimaryIp> rejected) {
            super("Hetzner %d раз подряд выдал IP, от которых бот уже уходил: %s".formatted(attempts, ips(rejected)));
        }

        private IpPoolExhaustedException(List<PrimaryIp> rejected, HetznerApi.ApiException cause) {
            super(rejected.isEmpty()
                    ? "Hetzner не даёт создать запасной IP — упёрся в лимит IP проекта"
                    : "Hetzner не даёт создать ещё IP — упёрся в лимит IP проекта, а все %d IP, которые он выдал до этого, бот уже покидал: %s"
                            .formatted(rejected.size(), ips(rejected)), cause);
        }

        private static String ips(List<PrimaryIp> rejected) {
            return String.join(", ", rejected.stream().map(PrimaryIp::ip).toList());
        }

    }

    private record PrimaryIp(long id, String ip) {

    }

    private record SpareTemplate(String name, String location, boolean autoDelete) {

    }

    // Claude: location — имя локации (nbg1): в ней создаётся запасной IP, к серверу из другой локации он не привяжется
    public record ServerInfo(String name, String status, String location, Long ipv4Id, String ipv4) {

        private static ServerInfo from(JsonNode server) {
            JsonNode ipv4 = server.path("public_net").path("ipv4");
            boolean hasIpv4 = ipv4.hasNonNull("id");
            return new ServerInfo(
                    server.path("name").asText(),
                    server.path("status").asText(),
                    server.path("location").path("name").asText(null),
                    hasIpv4 ? ipv4.path("id").asLong() : null,
                    hasIpv4 ? ipv4.path("ip").asText() : null);
        }

        public boolean running() {
            return "running".equals(status);
        }

    }

}
