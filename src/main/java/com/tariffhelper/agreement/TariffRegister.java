package com.tariffhelper.agreement;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Optional;

/**
 * The tariff register: one row per agreement group, exported from columns B to G of the sheet "Avtaler" in
 * tariff_register.xlsm (see tools/export_tariff_register.py). It is reference material for the model, so it can tell
 * from a payslip which tariffavtale applies, and the seniority rules (column O) the model assesses the work history
 * against. It holds no personal data.
 */
@Component
public class TariffRegister {

    static final String RESOURCE = "register/tariff-avtaler.json";

    /**
     * One row of the register. {@code id} to {@code typiskeYrker} are columns B to G of the sheet.
     *
     * @param ansiennitetsregler column O, "Relevant for beregning av ansiennitet - utvalgte utdrag": the seniority
     *                           rules of the agreement, or null when the sheet has none
     * @param agreementId the agreement file in {@code agreements/} this row maps to, or null when that agreement is not
     *                    modelled. Not from the Excel file: it is added by the export script.
     */
    public record Entry(String id, String agreementId, String navn, String hvemOmfattes, String avtaleparter,
                        String typiskeArbeidsgivere, String typiskeYrker, String ansiennitetsregler) {
    }

    private final List<Entry> entries;

    public TariffRegister() {
        ObjectMapper json = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        try (InputStream in = new ClassPathResource(RESOURCE).getInputStream()) {
            List<Entry> loaded = json.readValue(in, new TypeReference<List<Entry>>() { });
            if (loaded.isEmpty() || loaded.stream().anyMatch(e -> e.id() == null || e.id().isBlank())
                    || loaded.stream().map(Entry::id).distinct().count() != loaded.size()) {
                throw new IllegalStateException("The tariff register must have rows with unique ids");
            }
            this.entries = List.copyOf(loaded);
        } catch (IOException e) {
            throw new IllegalStateException("Could not load the tariff register", e);
        }
    }

    public List<Entry> findAll() {
        return entries;
    }

    /** The first row that maps to this agreement file, for example "ks-hta". */
    public Optional<Entry> findByAgreementId(String agreementId) {
        return entries.stream().filter(e -> e.agreementId() != null && e.agreementId().equals(agreementId)).findFirst();
    }

    /** The row with this register id (for example "KS-2026"), exact match. */
    public Optional<Entry> findById(String id) {
        return entries.stream().filter(e -> e.id().equals(id)).findFirst();
    }
}
