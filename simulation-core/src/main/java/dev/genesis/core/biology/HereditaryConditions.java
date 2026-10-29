package dev.genesis.core.biology;

import java.util.List;
import java.util.Optional;

import dev.genesis.core.biology.HereditaryCondition.InheritanceMode;

/**
 * Initial catalog: one condition per inheritance mode plus a recessive variant with a carrier effect.
 * Source for inheritance patterns: MedlinePlus Genetics, "Inheritance patterns" and "Complex or
 * multifactorial disorders"; diabetes type context: WHO fact sheet. Frequencies are game values.
 * Each further entry must pass a source check before being added; absence here is not a claim.
 */
public final class HereditaryConditions {
    public static final String HUNTINGTON = "huntington_disease";
    public static final String CYSTIC_FIBROSIS = "cystic_fibrosis";
    public static final String HEMOPHILIA_A = "hemophilia_a";
    public static final String SICKLE_CELL = "sickle_cell_disease";
    public static final String TYPE_2_DIABETES = "type_2_diabetes";

    // Order of frequencies: SUB_SAHARAN, EUROPEAN, EAST_ASIAN, SOUTH_ASIAN, WEST_ASIAN_N_AFRICAN, INDIGENOUS_AM, OCEANIAN.
    public static final List<HereditaryCondition> CATALOG = List.of(
            new HereditaryCondition(HUNTINGTON, "Болезнь Гентингтона", InheritanceMode.AUTOSOMAL_DOMINANT,
                    480, 1.0, uniform(.01), "Одна копия варианта; начало во взрослом возрасте."),
            new HereditaryCondition(CYSTIC_FIBROSIS, "Муковисцидоз", InheritanceMode.AUTOSOMAL_RECESSIVE,
                    0, 1.0, List.of(.005, .03, .003, .01, .02, .01, .005),
                    "Две копии варианта; носитель здоров."),
            new HereditaryCondition(HEMOPHILIA_A, "Гемофилия A", InheritanceMode.X_LINKED_RECESSIVE,
                    0, 1.0, uniform(.02), "Х-сцепленное; у XY проявляется при одном варианте."),
            new HereditaryCondition(SICKLE_CELL, "Серповидноклеточная болезнь", InheritanceMode.AUTOSOMAL_RECESSIVE,
                    6, 1.0, List.of(.08, .005, .002, .04, .03, .002, .02),
                    "Две копии; у носителя в малярийной среде игровая устойчивость к лихорадке переносчика."),
            new HereditaryCondition(TYPE_2_DIABETES, "Диабет 2 типа", InheritanceMode.MULTIFACTORIAL,
                    360, 1.0, uniform(.3),
                    "Много локусов риска плюс нагрузка среды; не связан с поведением как с виной."));

    private HereditaryConditions() { }

    public static Optional<HereditaryCondition> byId(String id) {
        return CATALOG.stream().filter(c -> c.id().equals(id)).findFirst();
    }

    private static List<Double> uniform(double value) {
        return List.of(value, value, value, value, value, value, value);
    }
}
