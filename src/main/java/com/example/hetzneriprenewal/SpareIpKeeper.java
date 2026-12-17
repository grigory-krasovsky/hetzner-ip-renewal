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
    // Claude: подбор упёрся в renewal.max-ip-attempts, и удачного подбора с тех пор не было
    private volatile boolean poolExhausted;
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
            boolean exhausted = e instanceof HetznerService.IpPoolExhaustedException;
            Instant retry = Instant.now().plus(exhausted ? properties.spareExhaustedRetryInterval() : properties.spareRetryInterval());
            failure = e.getMessage();
            retryAt = retry;
            if (exhausted) {
                log.error("Не удалось подобрать запасной IP: {} — повторю около {}", e.getMessage(), IpMonitor.TIME.format(retry));
            } else {
                log.error("Не удалось подобрать запасной IP", e);
            }
            // Claude: о том, что Hetzner выдаёт только заблокированные IP, бот сообщает и после сбоя другого рода: повтор теперь нескоро
            boolean notify = exhausted ? !poolExhausted : !failureNotified;
            failureNotified = true;
            if (exhausted) {
                poolExhausted = true;
            }
            if (notify) {
                ntfy.send(Priority.DEFAULT, "Нет запасного IP", exhausted
                        ? ("%s\nVPN это не мешает, но если IP заблокируют, сменить его, скорее всего, тоже не получится: смена "
                                + "запрашивает IP так же. Каждая попытка подбора создаёт и удаляет %d IP, поэтому повторю только около %s. "
                                + "Помогут больший renewal.max-ip-attempts или чистка blocked-ips.txt от IP, которые на самом деле "
                                + "не заблокированы, — после правки перезапустите бота.")
                                .formatted(e.getMessage(), properties.maxIpAttempts(), IpMonitor.TIME.format(retry))
                        : "%s\nVPN это не мешает, но если IP заблокируют, смена займёт несколько минут вместо одной. Повторю около %s."
                                .formatted(e.getMessage(), IpMonitor.TIME.format(retry)));
            }
            return;
        } finally {
            picking = false;
        }
        failure = null;
        retryAt = null;
        poolExhausted = false;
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

    /* Claude: Вызывается после каждой смены IP, удачной или нет: она могла забрать запасной. Если подбор упёрся
       в renewal.max-ip-attempts, срок повтора остаётся: смена этого не исправит, а добавит к выданным IP ещё и старый. */
    public synchronized void recheck() {
        generation++;
        spareIp = null;
        if (!poolExhausted) {
            retryAt = null;
        }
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
