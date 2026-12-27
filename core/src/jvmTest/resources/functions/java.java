package com.example.notes;

import java.util.List;

@Deprecated
public class Notebook<T> extends Base implements Runnable {
    private final List<String> items = new ArrayList<>();
    static int counter = 0;

    public Notebook(String name) {
        super(name);
    }

    @Override
    public void run() {
        if (items.isEmpty()) {
            return;
        }
        for (String item : items) {
            System.out.println(item);
        }
        while (true) {
            break;
        }
        switch (counter) {
            case 1:
                break;
        }
        try {
            work();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    protected static <K> List<K> collect(Map<K, String> map,
                                         int limit) throws IOException {
        return new ArrayList<>(map.keySet());
    }

    private interface Listener {
        void changed(String what);
    }

    enum Kind { A, B }

    record Point(int x, int y) {}

    synchronized void lock() {
        new Thread(() -> run()).start();
        return;
    }

    abstract class Inner {
        abstract int size();
    }
}
