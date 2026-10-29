package dev.genesis.core.factory.construction;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

final class FactoryConstructionTest {
    @Test void blueprintCopiesOnlyBoundedInstructionsAndOrdersFoundationsFirst() {
        var properties=new HashMap<>(Map.of("facing","east"));
        var upper=new FactoryBlueprint.Cell(new FactoryBlueprint.Offset(1,1,0),"genesis:assembler",properties,new FactoryBlueprint.Configuration("genesis:gear","", "",0));
        var base=new FactoryBlueprint.Cell(new FactoryBlueprint.Offset(1,0,0),"minecraft:stone",Map.of(),FactoryBlueprint.Configuration.EMPTY);
        var source=new ArrayList<>(List.of(upper,base)); var plan=new FactoryBlueprint(source); source.clear(); properties.clear();
        assertEquals(List.of(base,upper),plan.cells()); assertEquals("east",plan.cells().get(1).properties().get("facing"));
        assertThrows(UnsupportedOperationException.class,()->plan.cells().clear());
        assertEquals(plan,new FactoryBlueprint(plan.cells()));
    }
    @Test void rotationsAreReversibleAndInvalidDuplicateOrOversizedPlansFail() {
        var offset=new FactoryBlueprint.Offset(16,-3,-11);
        for(int turns=0;turns<4;turns++) assertEquals(offset,offset.rotate(turns).rotate(4-turns));
        var cell=new FactoryBlueprint.Cell(offset,"minecraft:stone",Map.of(),FactoryBlueprint.Configuration.EMPTY);
        assertThrows(IllegalArgumentException.class,()->new FactoryBlueprint(List.of(cell,cell)));
        assertThrows(IllegalArgumentException.class,()->new FactoryBlueprint.Offset(Integer.MIN_VALUE,0,0));
        assertThrows(IllegalArgumentException.class,()->new FactoryBlueprint.Configuration("arbitrary instructions","","",0));
        assertThrows(IllegalArgumentException.class,()->new FactoryBlueprint.Cell(offset,"minecraft:air",Map.of(),FactoryBlueprint.Configuration.EMPTY));
    }
    @Test void connectedPortsExtendRealCoverageAndADeletedRelayDisconnectsIt() {
        var a=port(1,0); var b=port(2,32); var c=port(3,64); var destination=new RoboportNetwork.Point(80,0,0);
        var network=new RoboportNetwork(List.of(c,a,b));
        assertEquals(80,network.distance(a.identity(),destination).orElseThrow());
        assertTrue(new RoboportNetwork(List.of(a,c)).distance(a.identity(),destination).isEmpty());
        assertEquals(network,new RoboportNetwork(List.of(b,c,a)));
        assertEquals(network.distance(a.identity(),destination),new RoboportNetwork(network.ports()).distance(a.identity(),destination));
        assertTrue(network.distance(a.identity(),new RoboportNetwork.Point(81,0,0)).isEmpty());
    }
    @Test void networkRejectsDuplicateIdentitiesPositionsAndExcessSize() {
        var a=port(1,0);
        assertThrows(IllegalArgumentException.class,()->new RoboportNetwork(List.of(a,a)));
        assertThrows(IllegalArgumentException.class,()->new RoboportNetwork(List.of(a,port(2,0))));
        assertThrows(IllegalArgumentException.class,()->new RoboportNetwork(java.util.stream.IntStream.range(1,34).mapToObj(i->port(i,i)).toList()));
    }
    private static RoboportNetwork.Port port(int identity,int x) { return new RoboportNetwork.Port(new UUID(0,identity).toString(),new RoboportNetwork.Point(x,0,0)); }
}
