package dev.genesis.core.biology;

/**
 * Broad continental founding populations used only to seed allele frequencies of inherited traits
 * (appearance, a few single-gene variants). Real human variation is continuous and groups overlap;
 * these are simplified game starting pools, and descendants mix freely through inheritance.
 * Ancestry grants no bonus or penalty to intelligence, morality, leadership, work, rights or social
 * value, and it is never used as a diagnosis: a variant is judged from the individual's own genome.
 */
public enum Ancestry {
    SUB_SAHARAN_AFRICAN("Африка к югу от Сахары"),
    EUROPEAN("Европа"),
    EAST_ASIAN("Восточная Азия"),
    SOUTH_ASIAN("Южная Азия"),
    WEST_ASIAN_NORTH_AFRICAN("Западная Азия и Северная Африка"),
    INDIGENOUS_AMERICAN("Коренные народы Америк"),
    OCEANIAN("Океания");

    private final String label;

    Ancestry(String label) { this.label = label; }

    public String label() { return label; }
}
