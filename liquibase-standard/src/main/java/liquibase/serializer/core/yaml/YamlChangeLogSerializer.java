package liquibase.serializer.core.yaml;

import liquibase.changelog.ChangeLogChild;
import liquibase.changelog.ChangeSet;
import liquibase.GlobalConfiguration;
import liquibase.serializer.ChangeLogSerializer;
import liquibase.serializer.LiquibaseSerializable;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.representer.Represent;
import org.yaml.snakeyaml.resolver.Resolver;

import java.io.*;
import java.math.BigDecimal;
import java.util.*;

public class YamlChangeLogSerializer extends YamlSerializer implements ChangeLogSerializer {

    @Override
    protected LiquibaseRepresenter getLiquibaseRepresenter(DumperOptions options) {
        return new ChangeLogRepresenter(options);
    }

    @Override
    protected Comparator<String> getComparator(LiquibaseSerializable object) {
        if (object instanceof ChangeSet) {
            return new ChangeSetComparator();
        } else {
            return super.getComparator(object);
        }
    }

    @Override
    public <T extends ChangeLogChild> void write(List<T> children, OutputStream out) throws IOException {
        List<Object> maps = new ArrayList<>();
        for (T child : children) {
            maps.add(toMap(child));
        }
        Map<String, Object> containerMap = new HashMap<>();
        containerMap.put("databaseChangeLog", maps);

        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(out, GlobalConfiguration.OUTPUT_FILE_ENCODING.getCurrentValue()));
        writer.write(yaml.dumpAsMap(containerMap));
        writer.write("\n");
        writer.flush();
    }


    @Override
    public void append(ChangeSet changeSet, File changeLogFile) throws IOException {
        //To change body of implemented methods use File | Settings | File Templates.
    }



    /**
     * Puts values in quotes that would lose something when the changelog is read: anything that looks like a date becomes
     * one in the local time zone and without fractions of a second, and decimals become floating point numbers.
     */
    private static class ChangeLogRepresenter extends LiquibaseRepresenter {

        ChangeLogRepresenter(DumperOptions options) {
            super(options);
        }

        @Override
        protected void init() {
            super.init();
            Represent text = representers.get(String.class);
            representers.put(String.class, data -> Resolver.TIMESTAMP.matcher((String) data).matches() ? quoted(data) : text.representData(data));
            Represent number = multiRepresenters.get(Number.class);
            multiRepresenters.put(Number.class, data -> isExactAsDouble(data.toString()) ? number.representData(data) : quoted(data));
        }

        private Node quoted(Object data) {
            return representScalar(Tag.STR, data.toString(), DumperOptions.ScalarStyle.DOUBLE_QUOTED);
        }

        private static boolean isExactAsDouble(String number) {
            try {
                BigDecimal exact = new BigDecimal(number);
                return exact.stripTrailingZeros().scale() <= 0 || new BigDecimal(Double.toString(exact.doubleValue())).compareTo(exact) == 0;
            } catch (NumberFormatException e) {
                return true;
            }
        }
    }

    private static class ChangeSetComparator implements Comparator<String> {
        private static final Map<String, Integer> order = new HashMap<>();

        static {
            order.put("id", 1);
            order.put("author", 2);
            order.put("changes", Integer.MAX_VALUE);
        }

        @Override
        public int compare(String o1, String o2) {
            Integer o1Order = order.get(o1);
            if (o1Order == null) {
                o1Order = 10;
            }

            Integer o2Order = order.get(o2);
            if (o2Order == null) {
                o2Order = 10;
            }

            int orderCompare = o1Order.compareTo(o2Order);

            if (orderCompare == 0) {
                return o1.compareTo(o2);
            }
            return orderCompare;
        }
    }

    @Override
    public int getPriority() {
        return PRIORITY_DEFAULT;
    }
}
