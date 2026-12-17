package com.example.hetzneriprenewal;

import com.example.hetzneriprenewal.HetznerService.Rotation;
import com.example.hetzneriprenewal.HetznerService.ServerInfo;
import com.example.hetzneriprenewal.NtfyClient.Priority;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

@Component
public class IpMonitor {

    private static final Logger log = LoggerFactory.getLogger(IpMonitor.class);

    static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(ZoneId.systemDefault());

    private final HetznerService hetzner;
    private final CascadeClient cascade;
    private final NtfyClient ntfy;
    private final SpareIpKeeper spare;
    private final IpJournal journal;
    private final RenewalProperties properties;
    private final Target cascadeTarget;
    private final Target dnsTarget;

    /* Claude: Состояние живёт только в памяти и сбрасывается перезапуском. Публичные методы synchronized:
       плановая проверка и команды из ntfy не должны выполняться одновременно. */
    private boolean started;
    private boolean paused;
    private Boolean serverRunning;
    private String serverIp;
    private Instant lastCheckAt;
    private Instant outageStartedAt;
    private boolean outageAlerted;
    private boolean cascadeBroken;
    private String lastRotation;
    // Claude: смена IP не удалась — сервер мог остаться выключенным, и его нужно включить
    private boolean powerOnPending;
    // Claude: IP, который поставила смена и который ещё не ответил; null — проверять нечего
    private String pendingIp;
    private Instant pendingIpDeadline;
    // Claude: сколько раз подряд бот сразу менял новый IP, потому что тот не ответил
    private int deadNewIps;

    public IpMonitor(HetznerService hetzner, CascadeClient cascade, DuckDnsClient duckDns, NtfyClient ntfy,
                     SpareIpKeeper spare, IpJournal journal, RenewalProperties properties) {
        this.hetzner = hetzner;
        this.cascade = cascade;
        this.ntfy = ntfy;
        this.spare = spare;
        this.journal = journal;
        this.properties = properties;
        this.cascadeTarget = new Target("Каскад", ip -> log.info("Каскад: {}", cascade.setTarget(ip)));
        this.dnsTarget = new Target("DuckDNS " + duckDns.domains(), duckDns::update);
    }

    @Scheduled(fixedDelayString = "${renewal.check-interval}")
    public synchronized void check() {
        if (!started) {
            started = true;
            ntfy.send(Priority.DEFAULT, "Бот запущен", "Проверяю сервер каждые %d мин. Команды: статус, сменить, пауза, продолжить."
                    .formatted(properties.checkInterval().toMinutes()));
        }
        if (paused) {
            return;
        }
        String ip = currentIp();
        if (ip == null) {
            /* Claude: сервер не работает или не отвечает Hetzner API (скорее всего, пропал интернет у самого бота) —
               недоступность IP тогда ничего не говорит о блокировке, поэтому отсчёт начинается заново */
            resetOutage();
            return;
        }
        cascadeTarget.sync(ip);
        dnsTarget.sync(ip);

        lastCheckAt = Instant.now();
        if (isReachable(ip, properties.probePort())) {
            deadNewIps = 0;
            if (outageStartedAt != null) {
                log.info("IP {} снова доступен", ip);
                if (outageAlerted) {
                    ntfy.send(Priority.DEFAULT, "IP снова доступен", "IP %s снова отвечает, менять его не нужно.".formatted(ip));
                }
            }
            resetOutage();
            checkCascade(ip);
            return;
        }
        if (outageStartedAt == null) {
            outageStartedAt = lastCheckAt;
        }
        Duration outage = Duration.between(outageStartedAt, lastCheckAt);
        log.warn("IP {} недоступен {} мин", ip, outage.toMinutes());
        if (outage.compareTo(properties.outageThreshold()) >= 0) {
            resetOutage();
            rotate(ip, "IP %s не отвечает %d мин — похоже, заблокирован".formatted(ip, outage.toMinutes()));
        } else if (!outageAlerted && outage.compareTo(properties.alertThreshold()) >= 0) {
            outageAlerted = true;
            ntfy.send(Priority.HIGH, "IP недоступен",
                    "IP %s не отвечает %d мин. Если не восстановится, около %s сменю его."
                            .formatted(ip, outage.toMinutes(), TIME.format(rotationDue())),
                    Command.ROTATE, Command.PAUSE);
        }
    }

    /* Claude: Проверяет IP, который только что поставила смена. Он тоже может оказаться заблокирован — тогда бот
       меняет его, как только истечёт renewal.new-ip-timeout, а не ждёт обычного порога недоступности. Если сразу
       пришлось сменить renewal.new-ip-retries IP подряд, дело, скорее всего, не в блокировке: бот предупреждает
       и дальше меняет IP только по обычному порогу. */
    @Scheduled(fixedDelayString = "${renewal.new-ip-probe-interval}")
    public synchronized void verifyNewIp() {
        if (pendingIp == null) {
            return;
        }
        if (isReachable(pendingIp, properties.probePort())) {
            log.info("Новый IP {} отвечает", pendingIp);
            pendingIp = null;
            deadNewIps = 0;
            resetOutage();
            return;
        }
        if (Instant.now().isBefore(pendingIpDeadline)) {
            return;
        }
        String ip = pendingIp;
        pendingIp = null;
        long timeout = properties.newIpTimeout().toMinutes();
        // Claude: сервер не работает, нет связи с Hetzner API или IP сменили вручную — тогда недоступность ничего не говорит о блокировке
        if (!ip.equals(currentIp())) {
            log.warn("Новый IP {} не ответил за {} мин, но это уже не текущий IP работающего сервера — не меняю", ip, timeout);
            return;
        }
        if (deadNewIps >= properties.newIpRetries()) {
            log.warn("Новый IP {} не ответил за {} мин, а это уже {}-я смена подряд — сразу больше не меняю", ip, timeout, deadNewIps + 1);
            ntfy.send(Priority.HIGH, "Новые IP не отвечают",
                    ("Сменил IP %d раз подряд, но ни один новый IP не ответил за %d мин, последний — %s. Похоже, дело не "
                            + "в блокировке IP: проверьте сервер в консоли Hetzner. Дальше сменю IP, только если он будет недоступен %d мин.")
                            .formatted(deadNewIps + 1, timeout, ip, properties.outageThreshold().toMinutes()),
                    Command.ROTATE, Command.STATUS);
            return;
        }
        deadNewIps++;
        resetOutage();
        rotate(ip, "Новый IP %s не ответил за %d мин после смены — похоже, тоже заблокирован".formatted(ip, timeout));
    }

    public synchronized void sendStatus() {
        if (!paused) {
            check();
        }
        ntfy.send(Priority.DEFAULT, "Статус", statusText(), Command.ROTATE, paused ? Command.RESUME : Command.PAUSE);
    }

    public synchronized void rotateNow() {
        String ip = currentIp();
        if (ip == null) {
            ntfy.send(Priority.DEFAULT, "IP не сменён",
                    "Сервер не работает, у него нет IPv4 или не отвечает Hetzner API — подробности в логе бота.");
            return;
        }
        resetOutage();
        // Claude: команда пользователя начинает счёт повторных смен заново
        deadNewIps = 0;
        rotate(ip, "Смена IP %s по команде".formatted(ip));
    }

    public synchronized void pause() {
        paused = true;
        resetOutage();
        pendingIp = null;
        log.info("Мониторинг на паузе");
        ntfy.send(Priority.DEFAULT, "Мониторинг на паузе",
                "IP не проверяется и не меняется автоматически, команда «сменить» работает. "
                        + "Пауза снимается командой «продолжить» или перезапуском бота.",
                Command.RESUME);
    }

    public synchronized void resume() {
        paused = false;
        log.info("Мониторинг возобновлён");
        check();
        ntfy.send(Priority.DEFAULT, "Мониторинг возобновлён", statusText(), Command.ROTATE, Command.PAUSE);
    }

    private String currentIp() {
        ServerInfo server;
        try {
            server = hetzner.getServer();
        } catch (RuntimeException e) {
            log.warn("Hetzner API недоступен: {}", e.getMessage());
            return null;
        }
        if (powerOnPending && "off".equals(server.status())) {
            server = powerOnAfterFailedRotation(server);
        }
        boolean running = server.running();
        if (running) {
            powerOnPending = false;
        }
        boolean changed = serverRunning == null ? !running : serverRunning != running;
        serverRunning = running;
        if (changed && running) {
            log.info("Сервер снова работает");
            ntfy.send(Priority.DEFAULT, "Сервер работает", "Сервер снова запущен, проверки возобновлены.");
        } else if (changed) {
            log.warn("Сервер в статусе {}", server.status());
            ntfy.send(Priority.HIGH, "Сервер не работает", powerOnPending
                    ? "Сервер выключен после неудачной смены IP, включить его не удалось. Пробую при каждой проверке, "
                            + "можно включить и в консоли Hetzner."
                    : "Статус сервера в Hetzner: %s. Пока он не запущен, IP не проверяется и не меняется."
                            .formatted(server.status()));
        }
        if (!running) {
            return null;
        }
        if (server.ipv4() == null) {
            log.error("У сервера нет основного IPv4 — привяжите IP вручную в консоли Hetzner");
            return null;
        }
        serverIp = server.ipv4();
        return serverIp;
    }

    private ServerInfo powerOnAfterFailedRotation(ServerInfo server) {
        log.warn("Сервер выключен после неудачной смены IP — включаю");
        try {
            hetzner.powerOn();
            ntfy.send(Priority.HIGH, "Сервер включён", "Сервер оставался выключенным после неудачной смены IP — включил его.");
            return hetzner.getServer();
        } catch (RuntimeException e) {
            log.error("Не удалось включить сервер", e);
            return server;
        }
    }

    private void rotate(String oldIp, String reason) {
        log.warn("{} — меняю IP", reason);
        pendingIp = null;
        int sparesBefore = spare.count();
        ntfy.send(Priority.HIGH, "Меняю IP", sparesBefore > 0
                ? reason + ". Переключаю на запасной IP, сервер будет недоступен около минуты."
                : reason + ". Запасной IP не готов — сервер может быть недоступен несколько минут.");
        Rotation rotation;
        try {
            rotation = hetzner.rotateIp();
        } catch (RuntimeException e) {
            spare.recheck();
            log.error("Не удалось сменить IP", e);
            powerOnPending = true;
            lastRotation = "%s, не удалась: %s".formatted(TIME.format(Instant.now()), e.getMessage());
            ntfy.send(Priority.URGENT, "Не удалось сменить IP",
                    "%s\nЕсли сервер остался выключенным, включу его при следующей проверке. Сменить IP снова попробую сам, если он будет недоступен %d мин."
                            .formatted(e.getMessage(), properties.outageThreshold().toMinutes()),
                    Command.ROTATE, Command.STATUS);
            return;
        }
        // Claude: запасной IP забран — SpareIpKeeper при следующем запуске пересчитает запасные и, если их нет, подберёт новые
        spare.recheck();
        String newIp = rotation.ip();
        log.info("IP сервера сменён: {} → {}{}", oldIp, newIp, rotation.fromSpare() ? " (запасной)" : "");
        serverIp = newIp;
        lastRotation = "%s, %s → %s%s".formatted(TIME.format(Instant.now()), oldIp, newIp, rotation.fromSpare() ? " (запасной)" : "");
        cascadeTarget.sync(newIp);
        dnsTarget.sync(newIp);
        String rejected = rotation.rejectedIps().isEmpty() ? ""
                : "\nHetzner выдавал уже заблокированные IP, их не взял: " + String.join(", ", rotation.rejectedIps());
        // Claude: на паузе IP не меняется автоматически, поэтому и новый не проверяется
        String verification = "";
        if (!paused) {
            pendingIp = newIp;
            pendingIpDeadline = Instant.now().plus(properties.newIpTimeout());
            if (deadNewIps < properties.newIpRetries()) {
                verification = "\nЕсли он не ответит за %d мин, сменю снова.".formatted(properties.newIpTimeout().toMinutes());
            }
        }
        ntfy.send(Priority.HIGH, "IP сменён", "%s → %s%s\nКаскад: %s\nDuckDNS: %s%s%s\n%s"
                .formatted(oldIp, newIp, rotation.fromSpare() ? " (запасной)" : "", cascadeState(newIp),
                        dnsTarget.pointsTo(newIp) ? "обновлён" : "не обновлён", rejected, verification,
                        spare.afterRotation(rotation.fromSpare(), sparesBefore)));
    }

    // Claude: на смену IP не влияет: если сервер доступен напрямую, а через каскад нет, сломан проброс на VPS
    private void checkCascade(String ip) {
        if (!cascadeTarget.pointsTo(ip)) {
            return;
        }
        boolean broken = !isReachable(cascade.host(), cascade.probePort());
        if (broken == cascadeBroken) {
            return;
        }
        cascadeBroken = broken;
        if (broken) {
            log.warn("Сервер доступен напрямую, но не через каскад {}:{}", cascade.host(), cascade.probePort());
            ntfy.send(Priority.HIGH, "Каскад не работает",
                    "Сервер %s отвечает напрямую, но не через %s:%d — похоже, сломан проброс на российском VPS или сам VPS."
                            .formatted(ip, cascade.host(), cascade.probePort()));
        } else {
            log.info("Каскад снова работает");
            ntfy.send(Priority.DEFAULT, "Каскад снова работает", "Сервер снова отвечает через " + cascade.host());
        }
    }

    private String statusText() {
        List<String> lines = new ArrayList<>();
        lines.add(paused ? "Мониторинг на паузе" : "Мониторинг включён");
        if (serverIp == null) {
            lines.add("Сервер: нет данных");
        } else {
            lines.add("Сервер: %s, IP %s".formatted(Boolean.TRUE.equals(serverRunning) ? "работает" : "не работает", serverIp));
            lines.add("Каскад: " + cascadeState(serverIp));
            lines.add("DuckDNS: " + (dnsTarget.pointsTo(serverIp) ? "указывает на текущий IP" : "не обновлён, повторю при проверке"));
        }
        if (lastCheckAt == null) {
            lines.add("Проверок ещё не было");
        } else if (outageStartedAt == null) {
            lines.add("Проверка %s: отвечает".formatted(TIME.format(lastCheckAt)));
        } else {
            lines.add("Проверка %s: не отвечает с %s, смена около %s"
                    .formatted(TIME.format(lastCheckAt), TIME.format(outageStartedAt), TIME.format(rotationDue())));
        }
        if (pendingIp != null) {
            lines.add("Новый IP %s ещё не ответил, если не ответит до %s — сменю снова".formatted(pendingIp, TIME.format(pendingIpDeadline)));
        }
        lines.add("Запасные IP: " + spare.state());
        lines.add("Резерв Hetzner: " + journal.estimate());
        lines.add("Последняя смена IP: " + (lastRotation == null ? "с запуска бота не было" : lastRotation));
        return String.join("\n", lines);
    }

    private String cascadeState(String ip) {
        if (!cascadeTarget.pointsTo(ip)) {
            return "не переключён на текущий IP, повторю при проверке";
        }
        return cascadeBroken ? "переключён, но сервер через него не отвечает" : "переключён на текущий IP";
    }

    private Instant rotationDue() {
        return outageStartedAt.plus(properties.outageThreshold());
    }

    private void resetOutage() {
        outageStartedAt = null;
        outageAlerted = false;
    }

    private boolean isReachable(String host, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), (int) properties.probeTimeout().toMillis());
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /* Claude: То, что должно указывать на текущий IP сервера: каскад или DuckDNS. Запомненный IP меняется
       только после успешного обновления, поэтому при ошибке следующая проверка повторит его. О сбое
       уведомляет один раз на каждый IP, о восстановлении — тоже. */
    private final class Target {

        private final String name;
        private final Consumer<String> update;
        private String syncedIp;
        private String failedIp;

        private Target(String name, Consumer<String> update) {
            this.name = name;
            this.update = update;
        }

        private boolean pointsTo(String ip) {
            return ip.equals(syncedIp);
        }

        private void sync(String ip) {
            if (pointsTo(ip)) {
                return;
            }
            try {
                update.accept(ip);
            } catch (RuntimeException e) {
                log.error("{}: не удалось перевести на {}", name, ip, e);
                if (!ip.equals(failedIp)) {
                    failedIp = ip;
                    ntfy.send(Priority.HIGH, name + ": ошибка",
                            "Не удалось перевести на %s: %s\nПовторяю при каждой проверке.".formatted(ip, e.getMessage()));
                }
                return;
            }
            syncedIp = ip;
            log.info("{} указывает на {}", name, ip);
            if (failedIp != null) {
                ntfy.send(Priority.DEFAULT, name + ": исправлено", "Теперь указывает на " + ip);
                failedIp = null;
            }
        }

    }

}
