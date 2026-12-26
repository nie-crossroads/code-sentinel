package sample;
import java.util.Map;
import java.util.List;
class Orders {
    void load(List<Integer> ids, OrderDao dao) {
        Map<Integer, String> rows = dao.loadAll(ids);
        for (Integer id : ids) {
            String name = rows.get(id);
        }
    }
}
