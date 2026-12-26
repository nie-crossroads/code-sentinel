package sample;
import java.util.Map;
import java.util.List;
import org.apache.ibatis.annotations.Select;
interface OrderDao {
    @Select("select name from orders where id = #{id}")
    String load(Integer id);
    @Select("select id, name from orders")
    Map<Integer, String> loadAll(List<Integer> ids);
}
