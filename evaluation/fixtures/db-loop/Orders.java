package sample;
import java.util.Map;
import java.util.List;
class Orders {
    void load(List<Integer> ids, OrderDao dao) {
        for (Integer id : ids) {
            String name = dao.load(id);
        }
    }
}
