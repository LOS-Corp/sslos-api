package com.laundry.common;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Chạy việc phụ (gửi MQTT, báo bo) sau khi transaction commit; không có transaction thì chạy ngay. */
public final class AfterCommit {

    private AfterCommit() {
    }

    /** Chạy khi transaction kết thúc (commit hoặc rollback), để dọn tài nguyên gắn với transaction. */
    public static void cleanup(Runnable task) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                task.run();
            }
        });
    }

    public static void run(Runnable task) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }
}
