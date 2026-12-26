package sample;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class BillingService {
    private final Ledger ledger;
    BillingService(Ledger ledger) { this.ledger = ledger; }
    public void pay() {
        ledger.save();
    }
}
