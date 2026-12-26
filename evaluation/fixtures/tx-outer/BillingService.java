package sample;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class BillingService {
    @Transactional
    public void pay() {
        this.save();
    }

    @Transactional
    public void save() {}
}
