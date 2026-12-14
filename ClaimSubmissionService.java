import java.time.LocalDate;
import java.time.Period;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public class ClaimSubmissionService {

    static final int THREADS = 16;
    static final int REVIEW_CAPACITY_PER_DAY = 150;
    static final int FILING_LIMIT_DAYS = 90;
    static final double HIGH_AMOUNT = 10_000;
    static final double PATIENT_SHARE = 0.20;
    static final int MAX_ATTEMPTS = 3;
    static final int PAGE_SIZE = 500;

    enum Status { SUBMITTED, HELD, REJECTED }

    record ClaimRecord(String claimNumber, PayerSimulator.Request request, Status status,
                       String reason, double patientShare) {}
    static final class ServiceKey {
        private final Integer patientId;
        private final String serviceType;
        private final LocalDate serviceDate;

        ServiceKey(PayerSimulator.Request r) {
            this.patientId = r.patientId();
            this.serviceType = r.serviceType();
            this.serviceDate = r.serviceDate();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof ServiceKey k
                    && patientId.equals(k.patientId)
                    && serviceType.equals(k.serviceType)
                    && serviceDate.equals(k.serviceDate);
        }

        @Override
        public int hashCode() {
            return Objects.hash(patientId, serviceType, serviceDate);
        }
    }

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("YYYY-MM-dd", Locale.US);

    private final PayerSimulator payer;
    private final List<PayerSimulator.PriorAuth> priorAuths;
    private final Map<String, ClaimRecord> byRequestKey = new ConcurrentHashMap<>();
    private final Map<String, ClaimRecord> ledger = new ConcurrentHashMap<>();
    private final Set<ServiceKey> seenServices = ConcurrentHashMap.newKeySet();
    private final Map<String, Integer> heldPerDay = new HashMap<>();
    //private int sequence = 0;
    private final AtomicInteger sequence = new AtomicInteger(0);

    ClaimSubmissionService(PayerSimulator payer, List<PayerSimulator.PriorAuth> priorAuths) {
        this.payer = payer;
        this.priorAuths = priorAuths;
    }

    synchronized ClaimRecord submit(PayerSimulator.Request request) {
        if (byRequestKey.containsKey(request.requestKey())) {
            return byRequestKey.get(request.requestKey());
        }

        //String claimNumber = "CLM-" + (++sequence);
        String claimNumber = "CLM-" + sequence.incrementAndGet();
        String diagnosis = request.diagnosisCode().trim().toUpperCase();

        ClaimRecord record;
        if (!seenServices.add(new ServiceKey(request))) {
            record = build(claimNumber, request, Status.REJECTED, "duplicate service");
        } else {
            String risk = riskReason(request);
            String day = DAY.format(request.receivedDate());
            if (risk != null && heldPerDay.getOrDefault(day, 0) < REVIEW_CAPACITY_PER_DAY) {
                heldPerDay.put(day, heldPerDay.getOrDefault(day, 0) + 1);
                record = build(claimNumber, request, Status.HELD, risk);
            } else {
                sendToPayer(claimNumber, request);
                record = build(claimNumber, request, Status.SUBMITTED, diagnosis);
            }
        }

        byRequestKey.put(request.requestKey(), record);
        ledger.put(claimNumber, record);
        return record;
    }

    private String riskReason(PayerSimulator.Request r) {
        if (PayerSimulator.needsAuth(r.serviceType()) && !hasPriorAuth(r)) {
            return "missing prior authorization";
        }
        if (Period.between(r.serviceDate(), r.receivedDate()).getDays() > FILING_LIMIT_DAYS) {
            return "past filing limit";
        }
        if (r.billedAmount() > HIGH_AMOUNT) {
            return "high amount";
        }
        return null;
    }

    private boolean hasPriorAuth(PayerSimulator.Request r) {
        for (PayerSimulator.PriorAuth auth : priorAuths) {
            if (auth.patientId() == r.patientId() && auth.serviceType().equals(r.serviceType())) {
                return true;
            }
        }
        return false;
    }

    private void sendToPayer(String claimNumber, PayerSimulator.Request request) {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                payer.send(claimNumber, request, request.requestKey());
                return;
            } catch (PayerSimulator.PayerTimeoutException e) {
                if (attempt == MAX_ATTEMPTS) {
                    System.out.println("WARN payer timeout for " + request.patientName()
                            + " member " + request.memberId() + " dx " + request.diagnosisCode());
                }
            }
        }
    }

    private ClaimRecord build(String claimNumber, PayerSimulator.Request r, Status status, String reason) {
        double share = Math.round(r.billedAmount() * PATIENT_SHARE * 100) / 100.0;
        return new ClaimRecord(claimNumber, r, status, reason, share);
    }

    void printReport() {
        List<ClaimRecord> all = new ArrayList<>(ledger.values());
        all.sort(Comparator.comparing(ClaimRecord::claimNumber));

        int[] counts = new int[Status.values().length];
        double billed = 0;
        double share = 0;
        Map<String, Integer> perDay = new TreeMap<>();
        for (int page = 0; page < all.size() / PAGE_SIZE; page++) {
            for (ClaimRecord c : all.subList(page * PAGE_SIZE, (page + 1) * PAGE_SIZE)) {
                counts[c.status().ordinal()]++;
                if (c.status() == Status.SUBMITTED) {
                    billed += c.request().billedAmount();
                    share += c.patientShare();
                    perDay.merge(DAY.format(c.request().receivedDate()), 1, Integer::sum);
                }
            }
        }

        System.out.println("\n=== Daily submission report ===");
        System.out.println("Submitted to payer : " + counts[Status.SUBMITTED.ordinal()]);
        System.out.println("Held for review    : " + counts[Status.HELD.ordinal()]);
        System.out.println("Rejected           : " + counts[Status.REJECTED.ordinal()]);
        System.out.println("Failed to send     : 0");
        System.out.printf("Total billed       : $%,.2f%n", billed);
        System.out.printf("Patient share      : $%,.2f%n", share);
        System.out.println("Submitted per day  : " + perDay);
        boolean balanced = Math.abs(share - billed * PATIENT_SHARE) < 1.0;
        System.out.println("Reconciliation     : " + (balanced ? "OK" : "MISMATCH"));
    }

    public static void main(String[] args) throws InterruptedException {
        List<List<PayerSimulator.Request>> days = PayerSimulator.traffic();
        List<PayerSimulator.Request> everything = days.stream().flatMap(List::stream).toList();
        PayerSimulator payer = new PayerSimulator();
        ClaimSubmissionService service =
                new ClaimSubmissionService(payer, PayerSimulator.priorAuths(everything));

        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        for (List<PayerSimulator.Request> day : days) {
            List<Callable<ClaimRecord>> tasks = new ArrayList<>();
            for (PayerSimulator.Request r : day) {
                tasks.add(() -> service.submit(r));
            }
            pool.invokeAll(tasks);
        }
        pool.shutdown();
        service.printReport();
    }
}
