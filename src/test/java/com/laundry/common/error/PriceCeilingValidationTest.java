package com.laundry.common.error;

import com.laundry.assisted.LaundryControllers;
import com.laundry.assisted.LaundryPriceItem;
import com.laundry.common.Money;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineDtos;
import com.laundry.machine.PriceProfileController;
import com.laundry.store.StoreDtos;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * N5 (UAT OWN-14, OWN-07): mọi ô giá bán lẻ có trần 5.000.000 đ. Đúng trần thì qua, vượt một đồng thì 400 với câu
 * "Giá tối đa 5.000.000 đ" (câu tự đặt nên GlobalExceptionHandler giữ nguyên cho web hiện).
 */
class PriceCeilingValidationTest {

    static final long MAX = Money.MAX_UNIT_PRICE_VND;
    static ValidatorFactory factory;
    static Validator validator;

    @BeforeAll
    static void setUp() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void tearDown() {
        factory.close();
    }

    private static Set<String> invalidFields(Object body) {
        Set<String> fields = new TreeSet<>();
        for (ConstraintViolation<Object> v : validator.validate(body)) {
            fields.add(v.getPropertyPath().toString());
        }
        return fields;
    }

    private static List<String> messages(Object body) {
        List<String> out = new ArrayList<>();
        for (ConstraintViolation<Object> v : validator.validate(body)) {
            out.add(ValidationText.message(v.getPropertyPath().toString(), v, v.getMessage()));
        }
        return out;
    }

    @Test
    void ceilingConstantsMatchTheirMessages() {
        assertThat(Money.MAX_UNIT_PRICE_MESSAGE).isEqualTo("Giá tối đa " + Money.format(MAX));
        assertThat(Money.MAX_PROMOTION_AMOUNT_MESSAGE)
                .isEqualTo("Số tiền giảm tối đa " + Money.format(Money.MAX_PROMOTION_AMOUNT_VND));
    }

    @Test
    void machinePriceAndDryerPackStopAtFiveMillion() {
        assertThat(invalidFields(new MachineDtos.SetPrice(MAX, "Đổi giá"))).isEmpty();
        assertThat(invalidFields(new MachineDtos.SetPrice(MAX + 1, "Đổi giá"))).containsExactly("priceVnd");
        assertThat(messages(new MachineDtos.SetPrice(MAX + 1, "Đổi giá"))).containsExactly("Giá tối đa 5.000.000 đ");
        assertThat(invalidFields(new MachineDtos.SetPrice(null, "Bỏ giá"))).isEmpty();

        assertThat(invalidFields(new MachineDtos.PackBody(10, MAX, true, "Gói"))).isEmpty();
        assertThat(invalidFields(new MachineDtos.PackBody(10, MAX + 1, true, "Gói"))).containsExactly("priceVnd");
    }

    @Test
    void priceProfileAndItsPacksStopAtFiveMillion() {
        PriceProfileController.PackBody okPack = new PriceProfileController.PackBody(10, MAX, true);
        PriceProfileController.PackBody badPack = new PriceProfileController.PackBody(10, MAX + 1, true);
        assertThat(invalidFields(okPack)).isEmpty();
        assertThat(invalidFields(badPack)).containsExactly("priceVnd");

        assertThat(invalidFields(new PriceProfileController.CreateBody("Sấy 10 kg", null, Machine.Type.DRYER, MAX, 30,
                List.of(okPack), null, null))).isEmpty();
        assertThat(invalidFields(new PriceProfileController.CreateBody("Sấy 10 kg", null, Machine.Type.DRYER, MAX + 1,
                30, List.of(badPack), null, null))).containsExactly("packs[0].priceVnd", "priceVnd");
        assertThat(invalidFields(new PriceProfileController.UpdateBody("Sấy 10 kg", null, Machine.Type.DRYER, MAX + 1,
                30, List.of(), null, "Đổi giá", 0L, null))).containsExactly("priceVnd");
    }

    @Test
    void laundryPriceItemsStopAtFiveMillion() {
        LaundryPriceItem.Category c = LaundryPriceItem.Category.values()[0];
        assertThat(invalidFields(new LaundryControllers.OwnerLaundryPriceController.CreateBody("KG", "Giặt sấy", c, MAX,
                0, false, "Thêm"))).isEmpty();
        assertThat(invalidFields(new LaundryControllers.OwnerLaundryPriceController.CreateBody("KG", "Giặt sấy", c,
                MAX + 1, 0, false, "Thêm"))).containsExactly("unitPrice");
        assertThat(invalidFields(new LaundryControllers.OwnerLaundryPriceController.UpdateBody(null, MAX + 1, null, null,
                null, "Sửa"))).containsExactly("unitPrice");
        assertThat(invalidFields(new LaundryControllers.OwnerLaundryPriceController.UpdateBody(null, null, null, null,
                null, "Sửa"))).isEmpty();
    }

    @Test
    void expressLaundryFeeStopsAtFiveMillion() throws Exception {
        assertThat(expressFeeViolations(MAX)).isEmpty();
        assertThat(expressFeeViolations(0L)).isEmpty();
        assertThat(expressFeeViolations(MAX + 1)).containsExactly("Giá tối đa 5.000.000 đ");
    }

    /** UpdateSettings có hơn 40 ô: dựng bằng constructor với mọi ô null trừ phí giặt nhanh, chỉ xét lỗi ô đó. */
    private static List<String> expressFeeViolations(Long fee) throws Exception {
        Constructor<?> ctor = StoreDtos.UpdateSettings.class.getConstructors()[0];
        Object[] args = new Object[ctor.getParameterCount()];
        int index = -1;
        for (int i = 0; i < args.length; i++) {
            if ("laundryExpressFeeVnd".equals(ctor.getParameters()[i].getName())) index = i;
        }
        assertThat(index).as("tên tham số laundryExpressFeeVnd (cần -parameters)").isGreaterThanOrEqualTo(0);
        args[index] = fee;
        List<String> out = new ArrayList<>();
        for (ConstraintViolation<Object> v : validator.validate(ctor.newInstance(args))) {
            if ("laundryExpressFeeVnd".equals(v.getPropertyPath().toString())) {
                out.add(ValidationText.message("laundryExpressFeeVnd", v, v.getMessage()));
            }
        }
        return out;
    }
}
