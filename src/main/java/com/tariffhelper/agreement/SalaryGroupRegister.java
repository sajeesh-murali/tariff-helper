package com.tariffhelper.agreement;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tariffhelper.domain.JobCategory;
import com.tariffhelper.domain.SalaryStep;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The lønnsgrupper (salary groups) and their pay tables, exported from the sheets "Lønnsgrupper" and "Lønnstabeller"
 * of Lansi_tariffregister.xlsx (see tools/export_tariff_register.py). The person picks one lønnsgruppe; the code looks
 * up pay in the table for it. Neither the groups' pay nor the tables are ever sent to the model, only the names,
 * examples and distinguishing text of the groups of the chosen agreement.
 *
 * Only groups marked "candidate" are offered, and only pay rows with status "Publisert" that are valid on the given
 * day. The Excel file leaves out Oslo kommune and Staten, so those agreements keep the tables in their own file.
 */
@Component
public class SalaryGroupRegister {

    static final String GROUPS_RESOURCE = "register/lonnsgrupper.json";
    static final String TABLES_RESOURCE = "register/lonnstabeller.json";
    private static final String CANDIDATE = "candidate";
    private static final String PUBLISHED = "Publisert";
    /** A group named like this has no education requirement; every other group counts as requiring one. */
    private static final Pattern NO_EDUCATION = Pattern.compile("(?i)ingen formelle utdanningskrav|ufaglært");

    record Group(String avtaleId, String agreementId, String id, String navn, String eksempler, String skiller,
                 String bruk) {
    }

    record PayRow(String avtaleId, String gruppeId, Integer fraAar, BigDecimal aarslonn, String lonnssystem,
                  String gyldigFra, String gyldigTil, String status) {
    }

    /** The categories and pay tables of one agreement file, from the register. */
    public record Result(String effectiveFrom, List<JobCategory> categories, Map<String, List<SalaryStep>> ladders) {
    }

    private final List<Group> groups;
    private final List<PayRow> payRows;

    public SalaryGroupRegister() {
        ObjectMapper json = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        try (InputStream g = new ClassPathResource(GROUPS_RESOURCE).getInputStream();
             InputStream t = new ClassPathResource(TABLES_RESOURCE).getInputStream()) {
            this.groups = List.copyOf(json.readValue(g, new TypeReference<List<Group>>() { }));
            this.payRows = List.copyOf(json.readValue(t, new TypeReference<List<PayRow>>() { }));
        } catch (IOException e) {
            throw new IllegalStateException("Could not load the salary groups", e);
        }
        if (groups.stream().map(Group::id).distinct().count() != groups.size()) {
            throw new IllegalStateException("The salary groups must have unique ids");
        }
    }

    /**
     * The lønnsgrupper of this agreement file and their pay tables valid on {@code day}, or empty when the register has
     * no usable group for it. A group with no pay row valid on that day is left out, so the person is never offered a
     * group the code cannot price.
     */
    public Optional<Result> forAgreement(String agreementId, LocalDate day) {
        List<JobCategory> categories = new ArrayList<>();
        Map<String, List<SalaryStep>> ladders = new LinkedHashMap<>();
        String latestFrom = null;
        for (Group group : groups) {
            if (!agreementId.equals(group.agreementId()) || !CANDIDATE.equals(group.bruk())) {
                continue;
            }
            List<PayRow> current = currentRows(group, day);
            if (current.isEmpty()) {
                continue;
            }
            ladders.put(group.id(), ladder(group, current));
            categories.add(new JobCategory(group.id(), group.navn(),
                    !NO_EDUCATION.matcher(group.navn()).find(), group.id(), null, group.eksempler(), group.skiller()));
            String from = current.get(0).gyldigFra();
            if (from != null && (latestFrom == null || from.compareTo(latestFrom) > 0)) {
                latestFrom = from;
            }
        }
        return categories.isEmpty() ? Optional.empty() : Optional.of(new Result(latestFrom, categories, ladders));
    }

    /** Published rows valid on the day, from the newest table when two tables overlap. */
    private List<PayRow> currentRows(Group group, LocalDate day) {
        String today = day.toString();
        List<PayRow> valid = payRows.stream()
                .filter(r -> group.id().equals(r.gruppeId()) && group.avtaleId().equals(r.avtaleId()))
                .filter(r -> PUBLISHED.equals(r.status()) && r.aarslonn() != null && r.fraAar() != null)
                .filter(r -> r.gyldigFra() != null && r.gyldigFra().compareTo(today) <= 0)
                .filter(r -> r.gyldigTil() == null || r.gyldigTil().compareTo(today) >= 0)
                .toList();
        String newest = valid.stream().map(PayRow::gyldigFra).max(Comparator.naturalOrder()).orElse(null);
        return valid.stream().filter(r -> r.gyldigFra().equals(newest))
                .sorted(Comparator.comparing(PayRow::fraAar)).toList();
    }

    private static List<SalaryStep> ladder(Group group, List<PayRow> rows) {
        List<SalaryStep> steps = new ArrayList<>();
        for (PayRow row : rows) {
            if (!steps.isEmpty() && steps.get(steps.size() - 1).fromYears() == row.fraAar()) {
                throw new IllegalStateException("Salary group " + group.id() + " has two pay rows for year "
                        + row.fraAar());
            }
            if (!steps.isEmpty() && row.aarslonn().compareTo(steps.get(steps.size() - 1).annualSalary()) < 0) {
                throw new IllegalStateException("Salary group " + group.id() + " pays less at " + row.fraAar()
                        + " years than at the step before");
            }
            steps.add(new SalaryStep(row.fraAar(), row.aarslonn()));
        }
        return steps;
    }
}
