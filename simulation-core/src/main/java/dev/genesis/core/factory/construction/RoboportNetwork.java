package dev.genesis.core.factory.construction;

import java.util.*;

/** Deterministic routes through a bounded, already observed component; distances are game travel units. */
public record RoboportNetwork(List<Port> ports) {
    public static final int MAX_PORTS=32, LINK_RADIUS=32, SERVICE_RADIUS=16;
    public record Point(int x,int y,int z) {
        public Point { if (Math.abs((long)x)>29_999_984 || Math.abs((long)z)>29_999_984 || Math.abs((long)y)>4096) throw new IllegalArgumentException("Invalid network point"); }
        public long distance(Point other) { return Math.abs((long)x-other.x)+Math.abs((long)y-other.y)+Math.abs((long)z-other.z); }
    }
    public record Port(String identity,Point point) {
        public Port { if (identity==null || !UUID.fromString(identity).toString().equals(identity)) throw new IllegalArgumentException("Invalid port identity"); Objects.requireNonNull(point); }
    }
    public RoboportNetwork {
        if (ports==null || ports.isEmpty() || ports.size()>MAX_PORTS) throw new IllegalArgumentException("Invalid network size");
        var ids=new HashSet<String>(); var points=new HashSet<Point>();
        for (Port port:ports) if (port==null || !ids.add(port.identity()) || !points.add(port.point())) throw new IllegalArgumentException("Duplicate network port");
        ports=ports.stream().sorted(Comparator.comparing(Port::identity)).toList();
    }
    public OptionalLong distance(String origin,Point target) {
        var distance=new HashMap<String,Long>(); var visited=new HashSet<String>();
        if (ports.stream().noneMatch(port->port.identity().equals(origin))) return OptionalLong.empty();
        distance.put(origin,0L); long best=Long.MAX_VALUE;
        for (int step=0;step<ports.size();step++) {
            Port current=null; long smallest=Long.MAX_VALUE;
            for (Port port:ports) { long value=distance.getOrDefault(port.identity(),Long.MAX_VALUE); if (!visited.contains(port.identity()) && value<smallest) { current=port; smallest=value; } }
            if (current==null) break;
            visited.add(current.identity()); long last=current.point().distance(target);
            if (last<=SERVICE_RADIUS) best=Math.min(best,Math.addExact(smallest,last));
            for (Port other:ports) { long edge=current.point().distance(other.point()); if (edge<=LINK_RADIUS) distance.merge(other.identity(),Math.addExact(smallest,edge),Math::min); }
        }
        return best==Long.MAX_VALUE?OptionalLong.empty():OptionalLong.of(best);
    }
}
