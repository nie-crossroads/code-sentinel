package sample;
import java.math.BigDecimal;
import java.math.RoundingMode;
class Amount {
    BigDecimal fee(double amount) {
        return BigDecimal.valueOf(amount).setScale(2, RoundingMode.CEILING);
    }
}
