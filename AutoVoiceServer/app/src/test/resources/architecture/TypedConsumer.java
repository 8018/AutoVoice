import com.autovoice.server.contracts.skill.EvaluationContract.*;
import com.autovoice.server.contracts.SessionContext;
import java.util.*;

public class TypedConsumer {
    public static void main(String[] args) {
        var bytes = new byte[] {11};
        var payload = new LinkedList<TreeMap<String,byte[]>>();
        payload.add(new TreeMap<>(Map.of("x",bytes)));
        var evt = new Event<>("event",1,"s","n",payload);
        var read = new Read<>("id","s","n",payload);
        var ctx = new SessionContext("id","zh",Map.of("data",payload));
        bytes[0] = 0;
        payload.clear();
        LinkedList<TreeMap<String,byte[]>> returned = evt.data();
        TreeMap<String,byte[]> first = returned.getFirst();
        if (first.get("x")[0] != 11) throw new AssertionError();
        first.get("x")[0] = 1;
        read.arguments().getFirst().clear();
        if (evt.data().getFirst().get("x")[0] != 11 || read.arguments().getFirst().get("x")[0] != 11) throw new AssertionError();
        var item = (Map<?,?>)((List<?>)ctx.attrs().get("data")).getFirst();
        ((byte[])item.get("x"))[0] = 2;
        if (((byte[])((Map<?,?>)((List<?>)ctx.attrs().get("data")).getFirst()).get("x"))[0] != 11) throw new AssertionError();
        System.out.println("TypedConsumer OK  LinkedList<TreeMap<String,byte[]>>  Event, Read and SessionContext isolated.");
    }
}
