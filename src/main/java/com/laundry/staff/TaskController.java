package com.laundry.staff;

import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import com.laundry.user.UserService;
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
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Phân công nhiệm vụ: Chủ cửa hàng giao việc (vệ sinh máy, kiểm tồn, trực quầy...) cho nhân viên; nhân viên xem việc
 * của mình và cập nhật tiến độ.
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Phân công nhiệm vụ")
public class TaskController {

    public enum Priority { LOW, NORMAL, HIGH }

    public enum Status { TODO, IN_PROGRESS, DONE, CANCELLED }

    private final JdbcTemplate jdbc;
    private final UserService users;
    private final AuditService audit;
    private final Clock clock;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class TaskView {
        private final UUID id;
        private final String title;
        private final String description;
        private final UUID assigneeId;
        private final String assigneeName;
        private final Priority priority;
        private final Status status;
        private final Instant dueAt;
        private final UUID machineId;
        private final String machineCode;
        private final UUID createdBy;
        private final String createdByName;
        private final Instant completedAt;
        private final String completionNote;
        private final Instant createdAt;
        private final Instant updatedAt;
        private final boolean overdue;

        public TaskView(UUID id, String title, String description, UUID assigneeId, String assigneeName, Priority priority, Status status, Instant dueAt, UUID machineId, String machineCode, UUID createdBy, String createdByName, Instant completedAt, String completionNote, Instant createdAt, Instant updatedAt, boolean overdue) {
            this.id = id;
            this.title = title;
            this.description = description;
            this.assigneeId = assigneeId;
            this.assigneeName = assigneeName;
            this.priority = priority;
            this.status = status;
            this.dueAt = dueAt;
            this.machineId = machineId;
            this.machineCode = machineCode;
            this.createdBy = createdBy;
            this.createdByName = createdByName;
            this.completedAt = completedAt;
            this.completionNote = completionNote;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
            this.overdue = overdue;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CreateBody {
        @NotBlank
        @Size(max = 160)
        private final String title;
        @Size(max = 1000)
        private final String description;
        @NotNull
        private final UUID assigneeId;
        private final Priority priority;
        private final Instant dueAt;
        private final UUID machineId;

        public CreateBody(String title, String description, UUID assigneeId, Priority priority, Instant dueAt, UUID machineId) {
            this.title = title;
            this.description = description;
            this.assigneeId = assigneeId;
            this.priority = priority;
            this.dueAt = dueAt;
            this.machineId = machineId;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class UpdateBody {
        @Size(max = 160)
        private final String title;
        @Size(max = 1000)
        private final String description;
        private final UUID assigneeId;
        private final Priority priority;
        private final Instant dueAt;
        private final Boolean clearDueAt;
        private final UUID machineId;
        private final Boolean clearMachine;

        public UpdateBody(String title, String description, UUID assigneeId, Priority priority, Instant dueAt, Boolean clearDueAt, UUID machineId, Boolean clearMachine) {
            this.title = title;
            this.description = description;
            this.assigneeId = assigneeId;
            this.priority = priority;
            this.dueAt = dueAt;
            this.clearDueAt = clearDueAt;
            this.machineId = machineId;
            this.clearMachine = clearMachine;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class StatusBody {
        @NotNull
        private final Status status;
        @Size(max = 500)
        private final String note;

        public StatusBody(Status status, String note) {
            this.status = status;
            this.note = note;
        }
    }

    private static final String SELECT =
            "select t.id, t.title, t.description, t.assignee_id, a.full_name, t.priority, t.status, t.due_at,\n"
            + "       t.machine_id, m.code, t.created_by, c.full_name, t.completed_at, t.completion_note,\n"
            + "       t.created_at, t.updated_at\n"
            + "from staff_tasks t join users a on a.id = t.assignee_id join users c on c.id = t.created_by\n"
            + "left join machines m on m.id = t.machine_id\n";

    private RowMapper<TaskView> row(Instant now) {
        return new RowMapper<TaskView>() {
            @Override
            public TaskView mapRow(ResultSet rs, int i) throws SQLException {
                Timestamp due = rs.getTimestamp(8);
                Status status = Status.valueOf(rs.getString(7));
                boolean open = status == Status.TODO || status == Status.IN_PROGRESS;
                return new TaskView(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getObject(4, UUID.class), rs.getString(5), Priority.valueOf(rs.getString(6)), status,
                        due == null ? null : due.toInstant(), rs.getObject(9, UUID.class), rs.getString(10),
                        rs.getObject(11, UUID.class), rs.getString(12),
                        rs.getTimestamp(13) == null ? null : rs.getTimestamp(13).toInstant(), rs.getString(14),
                        rs.getTimestamp(15).toInstant(), rs.getTimestamp(16).toInstant(),
                        open && due != null && due.toInstant().isBefore(now));
            }
        };
    }

    private static final String ORDER =
            " order by case t.status when 'IN_PROGRESS' then 0 when 'TODO' then 1 when 'DONE' then 2 else 3 end,\n"
            + "          case t.priority when 'HIGH' then 0 when 'NORMAL' then 1 else 2 end,\n"
            + "          t.due_at nulls last, t.created_at desc limit 500\n";

    @GetMapping("/api/owner/tasks")
    @Operation(summary = "Mọi nhiệm vụ đã giao; lọc theo trạng thái và nhân viên")
    @Transactional(readOnly = true)
    public List<TaskView> list(@RequestParam(required = false) Set<Status> status,
                               @RequestParam(required = false) UUID assigneeId) {
        StringBuilder where = new StringBuilder(" where true");
        List<Object> args = new ArrayList<>();
        if (status != null && !status.isEmpty()) {
            // Mỗi trạng thái một dấu "?"
            List<String> placeholders = new ArrayList<>();
            for (int i = 0; i < status.size(); i++) {
                placeholders.add("?");
            }
            where.append(" and t.status in (").append(String.join(",", placeholders)).append(")");
            for (Status s : status) {
                args.add(s.name());
            }
        }
        if (assigneeId != null) {
            where.append(" and t.assignee_id = ?");
            args.add(assigneeId);
        }
        return jdbc.query(SELECT + where + ORDER, row(clock.instant()), args.toArray());
    }

    @GetMapping("/api/staff/tasks")
    @Operation(summary = "Nhiệm vụ được giao cho tôi; mặc định chỉ việc chưa xong và việc xong trong 7 ngày")
    @Transactional(readOnly = true)
    public List<TaskView> mine(@RequestParam(defaultValue = "false") boolean all) {
        Instant now = clock.instant();
        String filter = all ? "" : " and (t.status in ('TODO', 'IN_PROGRESS') or t.updated_at >= ?)";
        List<Object> args = new ArrayList<>(List.of(Actor.userId()));
        if (!all) args.add(Timestamp.from(now.minusSeconds(7 * 86_400)));
        return jdbc.query(SELECT + " where t.assignee_id = ?" + filter + ORDER, row(now), args.toArray());
    }

    @PostMapping("/api/owner/tasks")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public TaskView create(@Valid @RequestBody CreateBody body) {
        users.requireStaff(body.getAssigneeId());
        requireMachine(body.getMachineId());
        UUID id = UUID.randomUUID();
        Priority priority = body.getPriority() == null ? Priority.NORMAL : body.getPriority();
        jdbc.update("insert into staff_tasks (id, title, description, assignee_id, priority, due_at, machine_id,"
                + " created_by)\n"
                + "values (?, ?, ?, ?, ?, ?, ?, ?)\n",
                id, body.getTitle().trim(), blank(body.getDescription()), body.getAssigneeId(), priority.name(),
                body.getDueAt() == null ? null : Timestamp.from(body.getDueAt()), body.getMachineId(), Actor.userId());
        audit.user("TASK_ASSIGNED", "staff_task", id.toString(), "Giao việc: " + body.getTitle().trim(), null,
                Map.of("assigneeId", body.getAssigneeId(), "priority", priority));
        return load(id);
    }

    @PutMapping("/api/owner/tasks/{id}")
    @Transactional
    public TaskView update(@PathVariable UUID id, @Valid @RequestBody UpdateBody body) {
        TaskView t = lock(id);
        Map<String, Object> before = new LinkedHashMap<>();
        Map<String, Object> after = new LinkedHashMap<>();
        if (body.getTitle() != null && !body.getTitle().isBlank() && !body.getTitle().trim().equals(t.getTitle())) {
            change(before, after, "title", t.getTitle(), body.getTitle().trim());
            jdbc.update("update staff_tasks set title = ? where id = ?", body.getTitle().trim(), id);
        }
        if (body.getDescription() != null && !Objects.equals(blank(body.getDescription()), t.getDescription())) {
            change(before, after, "description", t.getDescription(), blank(body.getDescription()));
            jdbc.update("update staff_tasks set description = ? where id = ?", blank(body.getDescription()), id);
        }
        if (body.getAssigneeId() != null && !body.getAssigneeId().equals(t.getAssigneeId())) {
            users.requireStaff(body.getAssigneeId());
            change(before, after, "assigneeId", t.getAssigneeId(), body.getAssigneeId());
            jdbc.update("update staff_tasks set assignee_id = ? where id = ?", body.getAssigneeId(), id);
        }
        if (body.getPriority() != null && body.getPriority() != t.getPriority()) {
            change(before, after, "priority", t.getPriority(), body.getPriority());
            jdbc.update("update staff_tasks set priority = ? where id = ?", body.getPriority().name(), id);
        }
        Instant due = Boolean.TRUE.equals(body.getClearDueAt()) ? null : body.getDueAt() != null ? body.getDueAt() : t.getDueAt();
        if (!Objects.equals(due, t.getDueAt())) {
            change(before, after, "dueAt", t.getDueAt(), due);
            jdbc.update("update staff_tasks set due_at = ? where id = ?", due == null ? null : Timestamp.from(due), id);
        }
        UUID machine = Boolean.TRUE.equals(body.getClearMachine()) ? null : body.getMachineId() != null ? body.getMachineId() : t.getMachineId();
        if (!Objects.equals(machine, t.getMachineId())) {
            requireMachine(machine);
            change(before, after, "machineId", t.getMachineId(), machine);
            jdbc.update("update staff_tasks set machine_id = ? where id = ?", machine, id);
        }
        if (after.isEmpty()) return t;
        touch(id);
        audit.user("TASK_UPDATED", "staff_task", id.toString(), "Sửa việc: " + t.getTitle(), before, after);
        return load(id);
    }

    /**
     * Nhân viên chuyển việc của mình: TODO → IN_PROGRESS → DONE (hoặc mở lại). Chủ cửa hàng chuyển được mọi việc,
     * kể cả hủy (CANCELLED).
     */
    @PutMapping("/api/staff/tasks/{id}/status")
    @Transactional
    public TaskView status(@PathVariable UUID id, @Valid @RequestBody StatusBody body) {
        TaskView t = lock(id);
        Actor.User me = Actor.user();
        boolean owner = me.has(Role.OWNER);
        if (!owner && !t.getAssigneeId().equals(me.getId())) throw new BusinessException(ErrorCode.FORBIDDEN, "Đây không phải việc được giao cho bạn");
        if (body.getStatus() == Status.CANCELLED && !owner) throw new BusinessException(ErrorCode.FORBIDDEN, "Chỉ Chủ cửa hàng hủy việc");
        if (t.getStatus() == Status.CANCELLED && !owner) throw new BusinessException(ErrorCode.ORDER_STATE, "Việc đã bị hủy");
        if (body.getStatus() == t.getStatus()) return t;
        boolean done = body.getStatus() == Status.DONE;
        Instant now = clock.instant();
        jdbc.update("update staff_tasks set status = ?, completed_at = ?, completion_note = ? where id = ?",
                body.getStatus().name(), done ? Timestamp.from(now) : null, done ? blank(body.getNote()) : t.getCompletionNote(), id);
        touch(id);
        audit.user("TASK_STATUS_CHANGED", "staff_task", id.toString(),
                blank(body.getNote()) != null ? body.getNote().trim() : "Cập nhật tiến độ: " + t.getTitle(),
                Map.of("status", t.getStatus()), Map.of("status", body.getStatus()));
        return load(id);
    }

    private TaskView load(UUID id) {
        List<TaskView> found = jdbc.query(SELECT + " where t.id = ?", row(clock.instant()), id);
        if (found.isEmpty()) {
            throw BusinessException.notFound("nhiệm vụ");
        }
        return found.get(0);
    }

    private TaskView lock(UUID id) {
        jdbc.query("select id from staff_tasks where id = ? for update", new RowCallbackHandler() {
            @Override
            public void processRow(ResultSet rs) {
                // chỉ khóa dòng, không đọc gì
            }
        }, id);
        return load(id);
    }

    private void touch(UUID id) {
        jdbc.update("update staff_tasks set updated_at = ?, version = version + 1 where id = ?", Timestamp.from(clock.instant()), id);
    }

    private void requireMachine(UUID machineId) {
        if (machineId == null) return;
        Integer n = jdbc.queryForObject("select count(*) from machines where id = ?", Integer.class, machineId);
        if (n == null || n == 0) throw BusinessException.notFound("máy");
    }

    private static void change(Map<String, Object> before, Map<String, Object> after, String key, Object from, Object to) {
        before.put(key, from);
        after.put(key, to);
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
