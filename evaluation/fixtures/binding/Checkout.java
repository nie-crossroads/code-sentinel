package sample;
class Checkout {
    int pay(CardFee service) {
        return service.fee("order");
    }
}
