package com.ticketing;

import java.util.Comparator;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.springframework.core.type.filter.TypeFilter;

/**
 * Module nào chạy ở service nào (ADR-0016). Cùng một jar: {@code ticketing.service} chọn vai, và các class không thuộc vai đó không
 * được Spring tạo. Bảng dưới đây là nơi duy nhất quyết định; khớp với dòng dài nhất.
 */
class DeploymentFilter implements TypeFilter, EnvironmentAware {

    enum Service {
        MONOLITH, CORE, INVENTORY, QUEUE,
        /** Bên đọc cho ban tổ chức (ADR-0020). Chạy cạnh monolith cũng như cạnh bản tách; không nối Postgres. */
        DASHBOARD
    }

    private static final Set<Service> EVERYWHERE = EnumSet.allOf(Service.class);
    private static final Set<Service> SPLIT = EnumSet.of(Service.CORE, Service.INVENTORY, Service.QUEUE);
    private static final Set<Service> CORE = EnumSet.of(Service.MONOLITH, Service.CORE);
    private static final Set<Service> INVENTORY = EnumSet.of(Service.MONOLITH, Service.INVENTORY);
    private static final Set<Service> QUEUE = EnumSet.of(Service.MONOLITH, Service.QUEUE);

    private static final Map<String, Set<Service>> RUNS_IN = Map.ofEntries(
            Map.entry("shared.", EVERYWHERE),
            Map.entry("shared.InFlightLimit", EnumSet.of(Service.MONOLITH)), // bản tách có gateway làm việc này
            Map.entry("region.", EVERYWHERE),
            Map.entry("identity.", EVERYWHERE),
            Map.entry("identity.internal.AuthController", CORE),
            Map.entry("identity.internal.OrganizerAdmin", CORE),
            Map.entry("identity.internal.EmailVerification", CORE),
            Map.entry("identity.internal.Passwords", CORE),
            Map.entry("identity.internal.StaffController", CORE),
            Map.entry("identity.internal.TwoFactor", CORE),
            Map.entry("identity.internal.TwoFactorController", CORE),
            Map.entry("identity.internal.PasswordReset", CORE),
            Map.entry("identity.internal.AccountDirectory", CORE),
            Map.entry("identity.internal.AccountSessions", CORE),
            Map.entry("identity.internal.AccountAdmin", CORE),
            Map.entry("identity.internal.PeerAccounts", CORE),
            Map.entry("catalog.", CORE),
            Map.entry("campaign.", CORE),
            Map.entry("order.", CORE),
            Map.entry("order.internal.DirectInventorySteps", EnumSet.of(Service.MONOLITH)),
            Map.entry("payment.", CORE),
            Map.entry("promotion.", CORE),
            Map.entry("ticketing.", CORE),
            Map.entry("notification.", CORE),
            Map.entry("resale.", CORE),
            Map.entry("transfer.", CORE),
            Map.entry("pricing.", CORE),
            Map.entry("changes.", CORE),
            Map.entry("audit.", CORE),
            Map.entry("inventory.", INVENTORY),
            Map.entry("waitingroom.", QUEUE),
            // Cổng chặn đứng ngay trước API giữ vé; nó chỉ cần danh sách phòng và khoá kiểm tra pass
            Map.entry("waitingroom.internal.QueueGate", INVENTORY),
            Map.entry("waitingroom.internal.QueuePass", EnumSet.of(Service.MONOLITH, Service.INVENTORY, Service.QUEUE)),
            Map.entry("waitingroom.internal.Rooms", EnumSet.of(Service.MONOLITH, Service.INVENTORY, Service.QUEUE)),
            Map.entry("dashboard.", EnumSet.of(Service.DASHBOARD)),
            Map.entry("remote.", SPLIT),
            Map.entry("remote.EndedSessionsClient", EnumSet.of(Service.INVENTORY, Service.QUEUE)),
            Map.entry("remote.SagaKafkaConfig", EnumSet.of(Service.CORE, Service.INVENTORY)),
            Map.entry("remote.core.", EnumSet.of(Service.CORE)),
            Map.entry("remote.inventory.", EnumSet.of(Service.INVENTORY)),
            Map.entry("remote.queue.", EnumSet.of(Service.QUEUE)));

    private static final String ROOT = DeploymentFilter.class.getPackageName() + ".";

    private Service service;

    @Override
    public void setEnvironment(Environment environment) {
        service = Service.valueOf(environment.getProperty("ticketing.service", "monolith").toUpperCase());
    }

    /** @return true = loại class này */
    @Override
    public boolean match(MetadataReader reader, MetadataReaderFactory factory) {
        return !runsIn(service, reader.getClassMetadata().getClassName());
    }

    static boolean runsIn(Service service, String className) {
        String name = className.substring(ROOT.length());
        if (name.indexOf('.') < 0) {
            return true; // class ở package gốc
        }
        return RUNS_IN.entrySet().stream().filter(e -> name.startsWith(e.getKey()))
                .max(Comparator.comparingInt(e -> e.getKey().length()))
                .orElseThrow(() -> new IllegalStateException("Module of " + className + " is not assigned to a service"))
                .getValue().contains(service);
    }
}
