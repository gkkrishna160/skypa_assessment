import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class PayerSimulator {

    public record Request(String requestKey, Integer patientId, String patientName, String memberId,
                          String serviceType, LocalDate serviceDate, LocalDate receivedDate,
                          String diagnosisCode, double billedAmount) {}

    public record PriorAuth(Integer patientId, String serviceType) {}

     public static class PayerTimeoutException extends Exception {
        public PayerTimeoutException() { super("payer timeout"); }
    }

    private final Map<String, String> accepted = new ConcurrentHashMap<>();
    private final Map<String, String> acceptedRequests = new ConcurrentHashMap<>();
    private final Map<String, Integer> attempts = new ConcurrentHashMap<>();

    public void send(String claimNumber, Request r, String idempotencyKey) throws PayerTimeoutException {
        sleep(1);
        int attempt = attempts.merge(r.requestKey(), 1, Integer::sum);
        int fate = Math.floorMod(r.requestKey().hashCode() * 31, 100);
        if (fate < 2) throw new PayerTimeoutException();                       
        if (fate < 6 && attempt == 1) throw new PayerTimeoutException();       
        accepted.putIfAbsent(idempotencyKey, claimNumber);
        acceptedRequests.put(idempotencyKey, r.requestKey());
        if (fate >= 6 && fate < 12 && attempt == 1) throw new PayerTimeoutException(); 
    }

    public List<String> acceptedRequestKeys() {
        return new ArrayList<>(acceptedRequests.values());
    }

    public static List<PriorAuth> priorAuths(List<Request> requests) {
        Random rng = new Random(11);
        List<PriorAuth> auths = new ArrayList<>();
        for (Request r : requests) {
            if (needsAuth(r.serviceType()) && rng.nextDouble() < 0.8) {
                auths.add(new PriorAuth(Integer.valueOf(r.patientId().intValue()), r.serviceType()));
            }
        }
        return auths;
    }

    public static boolean needsAuth(String serviceType) {
        return serviceType.equals("IMAGING") || serviceType.equals("SURGERY");
    }

    public static List<List<Request>> traffic() {
        Random rng = new Random(7);
        String[] types = {"VISIT", "VISIT", "VISIT", "VISIT", "VISIT", "LAB", "LAB",
                          "IMAGING", "IMAGING", "SURGERY"};
        String[] codes = {"E11.9", "I10", "J06.9", "M54.50", "K21.9"};
        List<List<Request>> days = new ArrayList<>();
        int n = 0;
        for (int d = 0; d < 4; d++) {
            LocalDate received = LocalDate.of(2026, 12, 28).plusDays(d);
            List<Request> day = new ArrayList<>();
            for (int i = 0; i < 1000; i++, n++) {
                int patient = 1 + rng.nextInt(2000);
                int age = rng.nextDouble() < 0.09 ? 91 + rng.nextInt(120) : 1 + rng.nextInt(60);
                String code = rng.nextDouble() < 0.006 ? null : codes[rng.nextInt(codes.length)];
                double amount = Math.round(Math.exp(5.8 + 1.4 * rng.nextGaussian()) * 100) / 100.0;
                Request r = new Request("REQ-" + n, patient, "Patient " + patient, "MBR" + (100000 + patient),
                        types[rng.nextInt(types.length)], received.minusDays(age), received, code, amount);
                day.add(r);
                double extra = rng.nextDouble();
                if (extra < 0.04) {
                    day.add(r);                   
                } else if (extra < 0.06) {            
                    day.add(new Request("REQ-" + n + "-B", r.patientId(), r.patientName(), r.memberId(),
                            r.serviceType(), r.serviceDate(), r.receivedDate(), r.diagnosisCode(),
                            r.billedAmount()));
                }
            }
            days.add(day);
        }
        return days;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
