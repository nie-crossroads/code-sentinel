package sample;
import java.math.BigDecimal;
import java.math.RoundingMode;
class Amount {
    BigDecimal fee(ExternalPrice source) {
        return new BigDecimal(source.amount()).setScale(2, RoundingMode.CEILING);
    }
}
