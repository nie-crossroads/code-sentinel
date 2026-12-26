package sample;
public class CardFee implements Fee {
    @Override
    public int fee(String order) {
        return order.length();
    }

    public int fee(int order) { return order; }
}
