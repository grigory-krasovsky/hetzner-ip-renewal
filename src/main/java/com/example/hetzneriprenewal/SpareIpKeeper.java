package com.example.hetzneriprenewal;

import com.example.hetzneriprenewal.NtfyClient.Priority;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/* Claude: Держит наготове запасной IP: при блокировке смена привязывает его, а не подбирает новый IP, пока сервер
   выключен. Подбор идёт в своём потоке планировщика: он занимает несколько минут, и проверки сервера и команды
   ждать его не должны. Пока запасной IP известен, плановый запуск к Hetzner не обращается. */
@Component
public class SpareIpKeeper {

    private static final Logger log = LoggerFactory.getLogger(SpareIpKeeper.class);

    private final HetznerService hetzner;
    private final NtfyClient ntfy;
    private final RenewalProperties properties;

    // Claude: пишет поток подбора, читают проверки и команды
    private volatile String spareIp;
    private volatile boolean picking;
    private volatile String failure;
    private volatile Instant retryAt;
    /* Claude: Растёт при каждой смене IP. Если смена прошла, пока шёл подбор, его результат не запоминается:
       смена могла забрать этот IP, и следующий запуск проверит заново. */
    private long generation;
    private boolean failureNotified;

    public SpareIpKeeper(HetznerService hetzner, NtfyClient ntfy, RenewalProperties properties) {
        this.hetzner = hetzner;
        this.ntfy = ntfy;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${renewal.spare-check-interval}")
    public void keep() {
        long startedGeneration;
        synchronized (this) {
            if (spareIp != null || (retryAt != null && Instant.now().isBefore(retryAt))) {
                return;
            }
            startedGeneration = generation;
        }
        picking = true;
        String ip;
        try {
            ip = hetzner.ensureSpare();
        } catch (RuntimeException e) {
            log.error("Не удалось подобрать запасной IP", e);
            failure = e.getMessage();
            retryAt = Instant.now().plus(properties.spareRetryInterval());
            if (!failureNotified) {
                failureNotified = true;
                ntfy.send(Priority.DEFAULT, "Нет запасного IP",
                        "%s\nVPN это не мешает, но если IP заблокируют, смена займёт несколько минут вместо одной. Повторю около %s."
                                .formatted(e.getMessage(), IpMonitor.TIME.format(retryAt)));
            }
            return;
        } finally {
            picking = false;
        }
        failure = null;
        retryAt = null;
        synchronized (this) {
            if (generation != startedGeneration) {
                return;
            }
            spareIp = ip;
        }
        log.info("Запасной IP: {}", ip);
        if (failureNotified) {
            failureNotified = false;
            ntfy.send(Priority.DEFAULT, "Запасной IP подобран", "Если текущий IP заблокируют, переключусь на " + ip);
        }
    }

    // Claude: вызывается после каждой смены IP, удачной или нет: она могла забрать запасной
    public synchronized void recheck() {
        generation++;
        spareIp = null;
        retryAt = null;
    }

    // Claude: null — запасной IP не подобран или ещё не проверен
    public String spareIp() {
        return spareIp;
    }

    public String state() {
        String ip = spareIp;
        if (ip != null) {
            return ip;
        }
        if (picking) {
            return "подбираю";
        }
        Instant retry = retryAt;
        if (failure != null && retry != null) {
            return "не подобран (%s), повторю около %s".formatted(failure, IpMonitor.TIME.format(retry));
        }
        return "проверяю";
    }

}
