package com.example.hetzneriprenewal;

import com.example.hetzneriprenewal.NtfyClient.Priority;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

/* Claude: Держит наготове запасные IP: при блокировке смена привязывает один из них, а не подбирает новый IP, пока
   сервер выключен. Новые подбираются пачкой по renewal.spare-count, только когда кончатся все: так Hetzner реже
   выдаёт IP из своего резерва, и они успевают из него выпасть. Подбор идёт в своём потоке планировщика: он занимает
   до нескольких минут, и проверки сервера и команды ждать его не должны. Пока запасные IP известны, плановый запуск
   к Hetzner не обращается. */
@Component
public class SpareIpKeeper {

    private static final Logger log = LoggerFactory.getLogger(SpareIpKeeper.class);

    private final HetznerService hetzner;
    private final NtfyClient ntfy;
    private final RenewalProperties properties;

    // Claude: пишет поток подбора, читают проверки и команды; null — запасные IP ещё не проверены
    private volatile List<String> spareIps;
    private volatile boolean picking;
    private volatile String failure;
    private volatile Instant retryAt;
    // Claude: подбор не дошёл до свежего IP (IpPoolExhaustedException), и удачного подбора с тех пор не было
    private volatile boolean poolExhausted;
    /* Claude: Растёт при каждой смене IP. Если смена прошла, пока шёл подбор, его результат не запоминается:
       смена могла забрать один из запасных, и следующий запуск проверит заново. */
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
            if (spareIps != null || (retryAt != null && Instant.now().isBefore(retryAt))) {
                return;
            }
            startedGeneration = generation;
        }
        picking = true;
        List<String> ips;
        try {
            ips = hetzner.ensureSpares(properties.spareCount());
        } catch (RuntimeException e) {
            boolean exhausted = e instanceof HetznerService.IpPoolExhaustedException;
            Instant retry = Instant.now().plus(exhausted ? properties.spareExhaustedRetryInterval() : properties.spareRetryInterval());
            failure = e.getMessage();
            retryAt = retry;
            if (exhausted) {
                log.error("Не удалось подобрать запасные IP: {} — повторю около {}", e.getMessage(), IpMonitor.TIME.format(retry));
            } else {
                log.error("Не удалось подобрать запасные IP", e);
            }
            // Claude: о том, что бот не дошёл до свежего IP, он сообщает и после сбоя другого рода: повтор теперь нескоро
            boolean notify = exhausted ? !poolExhausted : !failureNotified;
            failureNotified = true;
            if (exhausted) {
                poolExhausted = true;
            }
            if (notify) {
                ntfy.send(Priority.DEFAULT, "Нет запасных IP", exhausted
                        ? ("%s\nVPN это не мешает, но если IP заблокируют, сменить его, скорее всего, тоже не получится: смена "
                                + "запрашивает IP так же. Повторю около %s, не раньше: каждый подбор заново удаляет выданные IP "
                                + "и продлевает им жизнь в резерве Hetzner. Помогут больший renewal.max-ip-attempts или лимит IP "
                                + "проекта либо чистка blocked-ips.txt от IP, которые на самом деле не заблокированы, — после "
                                + "правки перезапустите бота.")
                                .formatted(e.getMessage(), IpMonitor.TIME.format(retry))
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
            spareIps = ips;
        }
        log.info("Запасные IP: {}", String.join(", ", ips));
        if (failureNotified) {
            failureNotified = false;
            ntfy.send(Priority.DEFAULT, "Запасные IP подобраны",
                    "Если текущий IP заблокируют, переключусь на один из них: " + String.join(", ", ips));
        }
    }

    /* Claude: Вызывается после каждой смены IP, удачной или нет: она могла забрать запасной. Если подбор не дошёл до
       свежего IP, срок повтора остаётся: смена этого не исправит, а добавит к выданным IP ещё и старый. */
    public synchronized void recheck() {
        generation++;
        spareIps = null;
        if (!poolExhausted) {
            retryAt = null;
        }
    }

    // Claude: 0 — запасных IP нет или они ещё не проверены
    public int count() {
        List<String> ips = spareIps;
        return ips == null ? 0 : ips.size();
    }

    /* Claude: Строка для уведомления о смене IP, после recheck(). before — сколько запасных IP было известно до смены:
       если она взяла один из них, а остались ещё, подбора не будет. */
    public String afterRotation(boolean fromSpare, int before) {
        if (fromSpare && before > 1) {
            return "Запасных IP осталось: %d.".formatted(before - 1);
        }
        Instant retry = retryAt;
        if (poolExhausted && retry != null) {
            return "Новые запасные IP подберу около %s.".formatted(IpMonitor.TIME.format(retry));
        }
        return "Подбираю новые запасные IP.";
    }

    public String state() {
        List<String> ips = spareIps;
        if (ips != null) {
            return "%s (%d из %d)".formatted(String.join(", ", ips), ips.size(), properties.spareCount());
        }
        if (picking) {
            return "подбираю";
        }
        Instant retry = retryAt;
        if (failure != null && retry != null) {
            return "не подобраны (%s), повторю около %s".formatted(failure, IpMonitor.TIME.format(retry));
        }
        return "проверяю";
    }

}
