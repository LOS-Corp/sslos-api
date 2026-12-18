package com.laundry.system;

import com.laundry.common.Search;
import com.laundry.audit.AuditService;
import com.laundry.common.Reasons;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.security.Actor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Quản lý sự cố cấp hệ thống (lỗi hệ thống, sự cố bảo mật, thiết bị, thanh toán, dữ liệu): ghi nhận, phân công,
 * theo dõi diễn biến và đóng kèm kết luận. Mọi thao tác ghi nhật ký thao tác.
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Admin · Sự cố")
public class IncidentController {

    public enum Category { SYSTEM, SECURITY, DEVICE, PAYMENT, DATA, OTHER }

    public enum Severity { LOW, MEDIUM, HIGH, CRITICAL }

    public enum Status { OPEN, INVESTIGATING, RESOLVED, CLOSED }

    private static String label(Status s) {
        switch (s) {
            case OPEN:
                return "mới mở";
            case INVESTIGATING:
                return "đang xử lý";
            case RESOLVED:
                return "đã xử lý";
            default:
                return "đã đóng";
        }
    }

    private static final Map<Status, Set<Status>> NEXT = Map.of(
            Status.OPEN, Set.of(Status.INVESTIGATING, Status.RESOLVED, Status.CLOSED),
            Status.INVESTIGATING, Set.of(Status.OPEN, Status.RESOLVED, Status.CLOSED),
            Status.RESOLVED, Set.of(Status.INVESTIGATING, Status.CLOSED),
            Status.CLOSED, Set.of(Status.INVESTIGATING));

    private final JdbcTemplate jdbc;
    private final AuditService audit;
    private final Clock clock;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class IncidentView {
        private final UUID id;
        private final String code;
        private final String title;
        private final String description;
        private final Category category;
        private final Severity severity;
        private final Status status;
        private final UUID reportedBy;
        private final String reportedByName;
        private final UUID assigneeId;
        private final String assigneeName;
        private final String resolution;
        private final Instant occurredAt;
        private final Instant resolvedAt;
        private final Instant createdAt;
        private final Instant updatedAt;
        /** V7: mốc phiên bản để hộp sửa/đổi trạng thái gửi lại {@code expectedVersion}. */
        private final long version;

        public IncidentView(UUID id, String code, String title, String description, Category category, Severity severity, Status status, UUID reportedBy, String reportedByName, UUID assigneeId, String assigneeName, String resolution, Instant occurredAt, Instant resolvedAt, Instant createdAt, Instant updatedAt, long version) {
            this.id = id;
            this.code = code;
            this.title = title;
            this.description = description;
            this.category = category;
            this.severity = severity;
            this.status = status;
            this.reportedBy = reportedBy;
            this.reportedByName = reportedByName;
            this.assigneeId = assigneeId;
            this.assigneeName = assigneeName;
            this.resolution = resolution;
            this.occurredAt = occurredAt;
            this.resolvedAt = resolvedAt;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
            this.version = version;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class NoteView {
        private final long id;
        private final String kind;
        private final String body;
        private final String fromStatus;
        private final String toStatus;
        private final UUID authorId;
        private final String authorName;
        private final Instant createdAt;

        public NoteView(long id, String kind, String body, String fromStatus, String toStatus, UUID authorId, String authorName, Instant createdAt) {
            this.id = id;
            this.kind = kind;
            this.body = body;
            this.fromStatus = fromStatus;
            this.toStatus = toStatus;
            this.authorId = authorId;
            this.authorName = authorName;
            this.createdAt = createdAt;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class DetailView {
        private final IncidentView incident;
        private final List<NoteView> notes;

        public DetailView(IncidentView incident, List<NoteView> notes) {
            this.incident = incident;
            this.notes = notes;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CreateBody {
        @NotBlank
        @Size(max = 160)
        private final String title;
        @Size(max = 2000)
        private final String description;
        @NotNull
        private final Category category;
        @NotNull
        private final Severity severity;
        private final Instant occurredAt;
        private final UUID assigneeId;

        public CreateBody(String title, String description, Category category, Severity severity, Instant occurredAt, UUID assigneeId) {
            this.title = title;
            this.description = description;
            this.category = category;
            this.severity = severity;
            this.occurredAt = occurredAt;
            this.assigneeId = assigneeId;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class UpdateBody {
        @Size(max = 160)
        private final String title;
        @Size(max = 2000)
        private final String description;
        private final Category category;
        private final Severity severity;
        private final UUID assigneeId;
        private final Boolean clearAssignee;
        @NotBlank
        private final String reason;
        /** V7: phiên bản client đọc lúc mở hộp; null = client cũ, bỏ qua kiểm tra. */
        private final Long expectedVersion;

        public UpdateBody(String title, String description, Category category, Severity severity, UUID assigneeId, Boolean clearAssignee, String reason, Long expectedVersion) {
            this.title = title;
            this.description = description;
            this.category = category;
            this.severity = severity;
            this.assigneeId = assigneeId;
            this.clearAssignee = clearAssignee;
            this.reason = reason;
            this.expectedVersion = expectedVersion;
        }
    }

    /** resolution bắt buộc khi chuyển sang RESOLVED / CLOSED. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class StatusBody {
        @NotNull
        private final Status status;
        @Size(max = 2000)
        private final String resolution;
        @NotBlank
        private final String reason;
        /** V7: phiên bản client đọc lúc mở hộp; null = client cũ, bỏ qua kiểm tra. */
        private final Long expectedVersion;

        public StatusBody(Status status, String resolution, String reason, Long expectedVersion) {
            this.status = status;
            this.resolution = resolution;
            this.reason = reason;
            this.expectedVersion = expectedVersion;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class NoteBody {
        @NotBlank
        @Size(max = 2000)
        private final String body;

        public NoteBody(String body) {
            this.body = body;
        }
    }

    private static final String SELECT = "select i.id, i.code, i.title, i.description, i.category, i.severity, i.status, i.reported_by, r.full_name,\n"
            + "       i.assignee_id, a.full_name, i.resolution, i.occurred_at, i.resolved_at, i.created_at, i.updated_at, i.version\n"
            + "from incidents i join users r on r.id = i.reported_by left join users a on a.id = i.assignee_id\n";

    private static final RowMapper<IncidentView> ROW = new RowMapper<IncidentView>() {
        @Override
        public IncidentView mapRow(ResultSet rs, int rowNum) throws SQLException {
            return new IncidentView(rs.getObject(1, UUID.class),
                    rs.getString(2), rs.getString(3), rs.getString(4), Category.valueOf(rs.getString(5)),
                    Severity.valueOf(rs.getString(6)), Status.valueOf(rs.getString(7)), rs.getObject(8, UUID.class),
                    rs.getString(9), rs.getObject(10, UUID.class), rs.getString(11), rs.getString(12),
                    rs.getTimestamp(13).toInstant(), instant(rs.getTimestamp(14)), rs.getTimestamp(15).toInstant(),
                    rs.getTimestamp(16).toInstant(), rs.getLong(17));
        }
    };

    @GetMapping("/api/admin/incidents")
    @Operation(summary = "Sự cố, mới nhất trước; status/severity/category để lọc, q tìm theo mã hoặc tiêu đề")
    @Transactional(readOnly = true)
    public List<IncidentView> list(@RequestParam(required = false) Set<Status> status,
                                   @RequestParam(required = false) Severity severity,
                                   @RequestParam(required = false) Category category,
                                   @RequestParam(required = false) String q) {
        StringBuilder where = new StringBuilder(" where true");
        List<Object> args = new ArrayList<>();
        if (status != null && !status.isEmpty()) {
            // Mỗi trạng thái một dấu ?, giá trị thêm vào args theo cùng thứ tự duyệt.
            List<String> placeholders = new ArrayList<>();
            for (int i = 0; i < status.size(); i++) {
                placeholders.add("?");
            }
            where.append(" and i.status in (").append(String.join(",", placeholders)).append(")");
            for (Status s : status) {
                args.add(s.name());
            }
        }
        if (severity != null) {
            where.append(" and i.severity = ?");
            args.add(severity.name());
        }
        if (category != null) {
            where.append(" and i.category = ?");
            args.add(category.name());
        }
        if (q != null && !q.isBlank()) {
            where.append(" and (lower(i.code) like ? or " + Search.sql("i.title") + " like ?)");
            String like = Search.like(q);
            args.add(like);
            args.add(like);
        }
        return jdbc.query(SELECT + where + " order by case when i.status in ('OPEN', 'INVESTIGATING') then 0 else 1 end,\n"
                + "          case i.severity when 'CRITICAL' then 0 when 'HIGH' then 1 when 'MEDIUM' then 2 else 3 end,\n"
                + "          i.occurred_at desc limit 500\n", ROW, args.toArray());
    }

    @GetMapping("/api/admin/incidents/{id}")
    @Transactional(readOnly = true)
    public DetailView get(@PathVariable UUID id) {
        return new DetailView(load(id), notes(id));
    }

    @PostMapping("/api/admin/incidents")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public DetailView create(@Valid @RequestBody CreateBody body) {
        UUID me = Actor.userId();
        if (body.getAssigneeId() != null) {
            requireAdmin(body.getAssigneeId());
        }
        Instant now = clock.instant();
        Instant occurred = body.getOccurredAt() == null ? now : body.getOccurredAt();
        if (occurred.isAfter(now.plusSeconds(60))) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Thời điểm xảy ra không được ở tương lai");
        }
        Long seq = jdbc.queryForObject("select nextval('incident_code_seq')", Long.class);
        String code = String.format("INC-%05d", seq);
        UUID id = UUID.randomUUID();
        jdbc.update("insert into incidents (id, code, title, description, category, severity, reported_by, assignee_id, occurred_at)\n"
                + "values (?, ?, ?, ?, ?, ?, ?, ?, ?)\n",
                id, code, body.getTitle().trim(), blank(body.getDescription()), body.getCategory().name(),
                body.getSeverity().name(), me, body.getAssigneeId(), Timestamp.from(occurred));
        addNote(id, me, "NOTE", "Ghi nhận sự cố", null, Status.OPEN.name());
        audit.user("INCIDENT_CREATED", "incident", id.toString(), "Ghi nhận sự cố " + code, null,
                Map.of("title", body.getTitle().trim(), "severity", body.getSeverity(), "category", body.getCategory()));
        return get(id);
    }

    @PutMapping("/api/admin/incidents/{id}")
    @Transactional
    public DetailView update(@PathVariable UUID id, @Valid @RequestBody UpdateBody body) {
        String reason = Reasons.require(body.getReason());
        IncidentView before = lock(id);
        // V7: hộp mở từ bản cũ (tab khác vừa lưu) thì từ chối thay vì ghi đè im lặng.
        BusinessException.requireFresh(body.getExpectedVersion(), before.getVersion());
        Map<String, Object> b = new LinkedHashMap<>();
        Map<String, Object> a = new LinkedHashMap<>();
        if (body.getTitle() != null && !body.getTitle().isBlank() && !body.getTitle().trim().equals(before.getTitle())) {
            b.put("title", before.getTitle());
            a.put("title", body.getTitle().trim());
            jdbc.update("update incidents set title = ? where id = ?", body.getTitle().trim(), id);
        }
        if (body.getDescription() != null && !java.util.Objects.equals(blank(body.getDescription()), before.getDescription())) {
            b.put("description", before.getDescription());
            a.put("description", blank(body.getDescription()));
            jdbc.update("update incidents set description = ? where id = ?", blank(body.getDescription()), id);
        }
        if (body.getCategory() != null && body.getCategory() != before.getCategory()) {
            b.put("category", before.getCategory());
            a.put("category", body.getCategory());
            jdbc.update("update incidents set category = ? where id = ?", body.getCategory().name(), id);
        }
        if (body.getSeverity() != null && body.getSeverity() != before.getSeverity()) {
            b.put("severity", before.getSeverity());
            a.put("severity", body.getSeverity());
            jdbc.update("update incidents set severity = ? where id = ?", body.getSeverity().name(), id);
        }
        UUID assignee = Boolean.TRUE.equals(body.getClearAssignee()) ? null
                : body.getAssigneeId() != null ? body.getAssigneeId() : before.getAssigneeId();
        if (!java.util.Objects.equals(assignee, before.getAssigneeId())) {
            if (assignee != null) {
                requireAdmin(assignee);
            }
            b.put("assigneeId", before.getAssigneeId());
            a.put("assigneeId", assignee);
            jdbc.update("update incidents set assignee_id = ? where id = ?", assignee, id);
        }
        if (a.isEmpty()) {
            return get(id);
        }
        touch(id);
        addNote(id, Actor.userId(), "NOTE", "Cập nhật: " + String.join(", ", a.keySet()) + " — " + reason, null, null);
        audit.user("INCIDENT_UPDATED", "incident", id.toString(), reason, b, a);
        return get(id);
    }

    @PutMapping("/api/admin/incidents/{id}/status")
    @Transactional
    public DetailView status(@PathVariable UUID id, @Valid @RequestBody StatusBody body) {
        String reason = Reasons.require(body.getReason());
        IncidentView before = lock(id);
        // V7: kiểm trước nhánh "trạng thái trùng" để tab cũ bị báo thay vì im lặng mất lý do.
        BusinessException.requireFresh(body.getExpectedVersion(), before.getVersion());
        if (body.getStatus() == before.getStatus()) {
            return get(id);
        }
        if (!NEXT.get(before.getStatus()).contains(body.getStatus())) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Sự cố đang " + label(before.getStatus()) + ", không chuyển sang " + label(body.getStatus()) + " được");
        }
        boolean closing = body.getStatus() == Status.RESOLVED || body.getStatus() == Status.CLOSED;
        String resolution = blank(body.getResolution());
        if (closing && resolution == null && before.getResolution() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Ghi kết luận xử lý trước khi đóng sự cố");
        }
        Instant now = clock.instant();
        jdbc.update("update incidents set status = ?, resolution = coalesce(?, resolution),\n"
                + "       resolved_at = case when ? then coalesce(resolved_at, ?) else null end\n"
                + "where id = ?\n", body.getStatus().name(), resolution, closing, Timestamp.from(now), id);
        touch(id);
        addNote(id, Actor.userId(), "STATUS", resolution != null ? reason + " — Kết luận: " + resolution : reason,
                before.getStatus().name(), body.getStatus().name());
        audit.user("INCIDENT_STATUS_CHANGED", "incident", id.toString(), reason, Map.of("status", before.getStatus()),
                Map.of("status", body.getStatus()));
        return get(id);
    }

    @PostMapping("/api/admin/incidents/{id}/notes")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public DetailView note(@PathVariable UUID id, @Valid @RequestBody NoteBody body) {
        load(id);
        addNote(id, Actor.userId(), "NOTE", body.getBody().trim(), null, null);
        touch(id);
        return get(id);
    }

    private IncidentView load(UUID id) {
        List<IncidentView> found = jdbc.query(SELECT + " where i.id = ?", ROW, id);
        if (found.isEmpty()) {
            throw BusinessException.notFound("sự cố");
        }
        return found.get(0);
    }

    private IncidentView lock(UUID id) {
        jdbc.query("select id from incidents where id = ? for update", new RowCallbackHandler() {
            @Override
            public void processRow(ResultSet rs) {
                // Chỉ khóa dòng, không cần đọc dữ liệu.
            }
        }, id);
        return load(id);
    }

    private List<NoteView> notes(UUID id) {
        return jdbc.query("select n.id, n.kind, n.body, n.from_status, n.to_status, n.author_id, u.full_name, n.created_at\n"
                + "from incident_notes n join users u on u.id = n.author_id where n.incident_id = ? order by n.id\n",
                new RowMapper<NoteView>() {
                    @Override
                    public NoteView mapRow(ResultSet rs, int rowNum) throws SQLException {
                        return new NoteView(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                                rs.getString(5), rs.getObject(6, UUID.class), rs.getString(7),
                                rs.getTimestamp(8).toInstant());
                    }
                }, id);
    }

    private void addNote(UUID id, UUID author, String kind, String body, String from, String to) {
        String text = body.length() > 2000 ? body.substring(0, 2000) : body;
        jdbc.update("insert into incident_notes (incident_id, author_id, kind, body, from_status, to_status) values (?, ?, ?, ?, ?, ?)",
                id, author, kind, text, from, to);
    }

    private void touch(UUID id) {
        jdbc.update("update incidents set updated_at = ?, version = version + 1 where id = ?", Timestamp.from(clock.instant()), id);
    }

    private void requireAdmin(UUID userId) {
        Integer n = jdbc.queryForObject("select count(*) from user_roles where user_id = ? and role = 'ADMIN'", Integer.class, userId);
        if (n == null || n == 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Chỉ phân công sự cố cho Quản trị viên");
        }
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
