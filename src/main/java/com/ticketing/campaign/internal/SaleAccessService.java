package com.ticketing.campaign.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.campaign.SalePhase;
import com.ticketing.shared.BusinessException;

/** Ai được mua trong đợt PRESALE (mã fan club) và VERIFIED_FAN (đăng ký + bốc thăm). */
@Service
class SaleAccessService {

    enum RegistrationStatus {
        /** Chưa bốc thăm. */
        PENDING,
        WON, LOST
    }

    /** @param seed null cho tới khi bốc thăm xong. sha256(seed) phải bằng {@code seedHash} đã công bố từ đầu. */
    record Lottery(long salePhaseId, Instant registrationEndsAt, int winnerCount, long registrations, String seedHash,
            Instant drawnAt, String seed) {
    }

    private static final Logger log = LoggerFactory.getLogger(SaleAccessService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SaleAccessRepository repo;
    private final CampaignRepository campaign;
    private final CampaignProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;

    SaleAccessService(SaleAccessRepository repo, CampaignRepository campaign, CampaignProperties props, TransactionTemplate tx,
            Clock clock) {
        this.repo = repo;
        this.campaign = campaign;
        this.props = props;
        this.tx = tx;
        this.clock = clock;
    }

    static CampaignRepository.Access presale(String code) {
        if (code == null || code.isBlank()) {
            throw BusinessException.invalid("PRESALE needs accessCode");
        }
        return new CampaignRepository.Access(codeHash(code), null, null, null);
    }

    static CampaignRepository.Access lottery(Instant registrationEndsAt, Instant startsAt, Integer winnerCount) {
        requireLottery(registrationEndsAt, startsAt, winnerCount);
        byte[] seed = new byte[32];
        RANDOM.nextBytes(seed);
        return new CampaignRepository.Access(null, registrationEndsAt, winnerCount, seed);
    }

    /**
     * Điều kiện mua sau khi sửa đợt. Bỏ trống trường nào thì giữ trường đó. Seed đã cam kết thì không bao giờ đổi, và người đã nhập mã cũ vẫn giữ quyền mua.
     */
    static CampaignRepository.Access edited(CampaignRepository.Locked old, Instant startsAt, String code, Instant registrationEndsAt, Integer winnerCount) {
        var a = old.access();
        return switch (old.phase().kind()) {
            case GENERAL -> a;
            case PRESALE -> code == null || code.isBlank() ? a : presale(code);
            case VERIFIED_FAN -> {
                Instant ends = registrationEndsAt == null ? a.registrationEndsAt() : registrationEndsAt;
                Integer winners = winnerCount == null ? a.winnerCount() : winnerCount;
                if (old.drawn() && !(ends.equals(a.registrationEndsAt()) && winners.equals(a.winnerCount()))) {
                    throw new BusinessException(HttpStatus.CONFLICT, "lottery-drawn", "The winners are already drawn");
                }
                requireLottery(ends, startsAt, winners);
                yield new CampaignRepository.Access(null, ends, winners, a.seed());
            }
        };
    }

    private static void requireLottery(Instant registrationEndsAt, Instant startsAt, Integer winnerCount) {
        if (registrationEndsAt == null || !registrationEndsAt.isBefore(startsAt) || winnerCount == null || winnerCount <= 0) {
            throw BusinessException.invalid("VERIFIED_FAN needs registrationEndsAt before startsAt and winnerCount > 0");
        }
    }

    /** Nhập mã một lần, trước hoặc trong giờ bán. */
    void unlock(long phaseId, long userId, String code) {
        var phase = phase(phaseId, SalePhase.Kind.PRESALE);
        if (code == null || !MessageDigest.isEqual(ascii(codeHash(code)), ascii(phase.codeHash()))) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "invalid-access-code", "Wrong access code");
        }
        repo.grant(phaseId, userId);
    }

    /** Idempotent: đăng ký lại trả về trạng thái hiện tại. */
    RegistrationStatus register(long phaseId, long userId, String deviceId) {
        if (deviceId.isBlank() || deviceId.length() > 100) {
            throw BusinessException.invalid("X-Device-Id must have 1 to 100 characters");
        }
        var phase = phase(phaseId, SalePhase.Kind.VERIFIED_FAN);
        if (!repo.register(phaseId, userId, deviceId, clock.instant()) && !repo.isRegistered(phaseId, userId)) {
            throw new BusinessException(HttpStatus.CONFLICT, "registration-closed",
                    "Registration ended at " + phase.registrationEndsAt());
        }
        return status(phaseId, userId);
    }

    RegistrationStatus status(long phaseId, long userId) {
        if (!repo.isRegistered(phaseId, userId)) {
            throw BusinessException.notFound("registration for sale phase", phaseId);
        }
        // Đọc drawn_at trước quyền mua: ngược lại thì bốc thăm xong ở giữa sẽ báo nhầm người trúng là trượt.
        if (phase(phaseId, SalePhase.Kind.VERIFIED_FAN).drawnAt() == null) {
            return RegistrationStatus.PENDING;
        }
        return campaign.hasAccess(phaseId, userId) ? RegistrationStatus.WON : RegistrationStatus.LOST;
    }

    Lottery lottery(long phaseId) {
        var p = phase(phaseId, SalePhase.Kind.VERIFIED_FAN);
        return new Lottery(phaseId, p.registrationEndsAt(), p.winnerCount(), repo.registrations(phaseId),
                HexFormat.of().formatHex(sha256(p.seed())), p.drawnAt(),
                p.drawnAt() == null ? null : HexFormat.of().formatHex(p.seed()));
    }

    @Scheduled(fixedDelayString = "${ticketing.campaign.lottery-interval}")
    void drawClosedLotteries() {
        boolean drew;
        do {
            drew = Boolean.TRUE.equals(tx.execute(s -> {
                Instant now = clock.instant();
                var phase = repo.lockPhaseToDraw(now);
                phase.ifPresent(id -> {
                    int winners = repo.draw(id, props.maxAccountsPerDevice());
                    repo.markDrawn(id, now);
                    log.info("Drew {} winners for sale phase {}", winners, id);
                });
                return phase.isPresent();
            }));
        } while (drew);
    }

    private SaleAccessRepository.Phase phase(long id, SalePhase.Kind kind) {
        return repo.phase(id).filter(p -> p.kind() == kind)
                .orElseThrow(() -> BusinessException.notFound(kind + " sale phase", id));
    }

    /** Hash nhanh là đủ: mã dùng chung cho cả fan club, và được kiểm tra dồn dập lúc mở bán. Chống dò mã bằng rate limit. */
    private static String codeHash(String code) {
        return HexFormat.of().formatHex(sha256(code.strip().getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] sha256(byte[] in) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(in);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
