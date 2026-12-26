package sample;
class CardFeeTest {
    void verifiesFee() {
        assert new CardFee().fee("abc") == 3;
    }
}
