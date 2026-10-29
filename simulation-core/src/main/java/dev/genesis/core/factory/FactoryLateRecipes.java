package dev.genesis.core.factory;

import java.util.Map;

/** Independent game balances for late industrial materials; no real engineering process is simulated. */
final class FactoryLateRecipes {
    private FactoryLateRecipes() { }
    static void register(Map<String,FactoryRecipe> recipes) {
        add(recipes,"processing_unit",FactoryCatalog.ASSEMBLER,m("genesis:circuit",4,"genesis:advanced_circuit",2),m("genesis:processing_unit",1),
                m("genesis:sulfuric_acid",20),Map.of(),1200,100,"advanced_electronics");
        add(recipes,"low_density_structure",FactoryCatalog.ASSEMBLER,m("genesis:copper_plate",4,"genesis:steel_plate",2,"genesis:plastic",2),
                m("genesis:low_density_structure",1),Map.of(),Map.of(),1000,100,"advanced_electronics");
        add(recipes,"solid_fuel",FactoryCatalog.CHEMICAL_PLANT,Map.of(),m("genesis:solid_fuel",1),m("genesis:petroleum",20),Map.of(),300,40,"oil_processing");
        add(recipes,"rocket_fuel",FactoryCatalog.CHEMICAL_PLANT,m("genesis:solid_fuel",4),m("genesis:rocket_fuel",1),m("genesis:light_oil",20),Map.of(),1200,100,"high_technology");
        add(recipes,"basic_oil_refining",FactoryCatalog.OIL_REFINERY,Map.of(),Map.of(),m("genesis:crude_oil",100),m("genesis:petroleum",60),600,80,"oil_processing");
        add(recipes,"coal_liquefaction",FactoryCatalog.OIL_REFINERY,m("minecraft:coal",2),Map.of(),m("genesis:steam",50),
                m("genesis:heavy_oil",60,"genesis:light_oil",20,"genesis:petroleum",10),1000,100,"advanced_electronics");
        add(recipes,"uranium_separation",FactoryCatalog.CENTRIFUGE,m("genesis:uranium_ingot",4),m("genesis:enriched_uranium",1,"genesis:uranium_residue",3),
                Map.of(),Map.of(),2400,160,"nuclear_processing");
        add(recipes,"uranium_enrichment",FactoryCatalog.CENTRIFUGE,m("genesis:uranium_residue",8,"genesis:enriched_uranium",1),
                m("genesis:enriched_uranium",2,"genesis:uranium_residue",4),Map.of(),Map.of(),4000,200,"nuclear_processing");
        add(recipes,"enriched_fuel_cell",FactoryCatalog.CENTRIFUGE,m("genesis:enriched_uranium",1,"genesis:uranium_residue",3,"genesis:steel_plate",1,"genesis:empty_canister",1),
                m("genesis:uranium_fuel_cell",1),Map.of(),Map.of(),2400,160,"nuclear_processing");
        simple(recipes,"ammunition",m("genesis:iron_plate",2),m("genesis:ammunition",8),"steel_processing");
        simple(recipes,"repair_pack",m("genesis:gear",1,"genesis:circuit",1),m("genesis:repair_pack",1),"automation");
        simple(recipes,"science_military",m("genesis:ammunition",2,"genesis:iron_plate",1),m("genesis:science_military",1),"steel_processing");
        simple(recipes,"science_production",m("genesis:factory_furnace",1,"genesis:productivity_module",1,"minecraft:rail",2),m("genesis:science_production",3),"advanced_electronics");
        simple(recipes,"science_hightech",m("genesis:processing_unit",1,"genesis:low_density_structure",1,"genesis:battery",2),m("genesis:science_hightech",2),"advanced_electronics");
        simple(recipes,"rocket_part",m("genesis:processing_unit",2,"genesis:low_density_structure",2,"genesis:rocket_fuel",1),m("genesis:rocket_part",1),"rocket_engineering");
        simple(recipes,"satellite",m("genesis:processing_unit",2,"genesis:solar_panel",1,"genesis:accumulator",1,"genesis:low_density_structure",2),m("genesis:satellite",1),"rocket_engineering");
    }
    private static void simple(Map<String,FactoryRecipe> recipes,String id,Map<String,Integer> in,Map<String,Integer> out,String tech) {
        add(recipes,id,FactoryCatalog.ASSEMBLER,in,out,Map.of(),Map.of(),800,80,tech);
    }
    private static void add(Map<String,FactoryRecipe> recipes,String id,String machine,Map<String,Integer> in,Map<String,Integer> out,
                            Map<String,Integer> fluidsIn,Map<String,Integer> fluidsOut,int energy,int ticks,String tech) {
        FactoryExpansion.add(recipes,new FactoryRecipe("genesis:"+id,machine,in,out,fluidsIn,fluidsOut,energy,ticks,tech==null?null:"genesis:"+tech));
    }
    private static Map<String,Integer> m(Object... pairs) {
        var values=new java.util.TreeMap<String,Integer>();
        for(int i=0;i<pairs.length;i+=2) values.put((String)pairs[i],(Integer)pairs[i+1]);
        return values;
    }
}
