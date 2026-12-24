package com.laundry.issue;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** {@link RefundTickets} giả cho test đơn vị: câu về tiền trả về đúng chữ cho trước. */
public final class TestRefunds {

    private TestRefunds() {
    }

    public static RefundTickets saying(String moneyNote) {
        RefundTickets refunds = mock(RefundTickets.class);
        when(refunds.moneyNote(any())).thenReturn(moneyNote);
        when(refunds.kioskNote(any())).thenReturn(moneyNote.isEmpty() ? "" : " " + moneyNote + ".");
        return refunds;
    }
}
