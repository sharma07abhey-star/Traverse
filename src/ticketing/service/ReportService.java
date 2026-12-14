package ticketing.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.DoubleSummaryStatistics;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

import ticketing.io.TicketExporter;

import ticketing.exception.NotFoundException;
import ticketing.model.Baggage;
import ticketing.model.BaggageStatus;
import ticketing.model.BookingStatus;
import ticketing.model.Booking;
import ticketing.model.Passenger;
import ticketing.model.TravelClass;
import ticketing.model.Trip;
import ticketing.repository.BookingRepository;
import ticketing.repository.Repository;

/** Reports built purely with lambdas and the Stream API (filter, map, sorted, distinct, limit, skip, collect). */
public class ReportService {
    private final Repository<Passenger> passengers;
    private final Repository<Trip> trips;
    private final BookingRepository bookings;

    public ReportService(Repository<Passenger> passengers, Repository<Trip> trips, BookingRepository bookings) {
        this.passengers = passengers;
        this.trips = trips;
        this.bookings = bookings;
    }

    private List<Booking> confirmed() {
        return bookings.findAll().stream().filter(Booking::isActive).collect(Collectors.toList());
    }

    /** Revenue (fare + baggage fee) per trip, highest first. */
    public String revenueReport() {
        Map<Integer, Trip> tripById = trips.findAll().stream().collect(Collectors.toMap(Trip::getId, t -> t));
        Map<Integer, Double> revenue = confirmed().stream()
                .collect(Collectors.groupingBy(Booking::getTripId, Collectors.summingDouble(Booking::getTotal)));

        StringBuilder sb = new StringBuilder("--- Revenue per trip (confirmed bookings) ---\n");
        revenue.entrySet().stream()
                .sorted(Map.Entry.<Integer, Double>comparingByValue().reversed())
                .forEach(e -> sb.append(String.format("  %-8s %-12s -> %-12s Rs %,12.2f%n",
                        tripById.get(e.getKey()).getFlightNo(),
                        tripById.get(e.getKey()).getOrigin(),
                        tripById.get(e.getKey()).getDestination(), e.getValue())));
        double total = revenue.values().stream().mapToDouble(Double::doubleValue).sum();
        sb.append(String.format("  %-36s Rs %,12.2f", "TOTAL", total));
        return sb.toString();
    }

    /** Seats sold vs capacity per trip. */
    public String occupancyReport() {
        Map<Integer, Long> sold = confirmed().stream()
                .collect(Collectors.groupingBy(Booking::getTripId, Collectors.counting()));
        StringBuilder sb = new StringBuilder("--- Seat occupancy ---\n");
        trips.findAll().stream()
                .sorted((a, b) -> Double.compare(occupancy(b, sold), occupancy(a, sold)))
                .forEach(t -> sb.append(String.format("  %-8s %-12s -> %-12s %3d / %-3d seats  %5.1f%%%n",
                        t.getFlightNo(), t.getOrigin(), t.getDestination(),
                        sold.getOrDefault(t.getId(), 0L), t.getTotalSeats(), occupancy(t, sold))));
        return sb.toString().trim();
    }

    private double occupancy(Trip t, Map<Integer, Long> sold) {
        return 100.0 * sold.getOrDefault(t.getId(), 0L) / t.getTotalSeats();
    }

    /** Baggage statistics and fee income split by travel class. */
    public String baggageFeeReport() {
        Map<Integer, Booking> bookingById = confirmed().stream()
                .collect(Collectors.toMap(Booking::getId, Function.identity()));
        List<Baggage> bags = bookings.findAllBaggage().stream()
                .filter(g -> g.getStatus() != BaggageStatus.CANCELLED)
                .collect(Collectors.toList());

        double totalFees = bags.stream().mapToDouble(Baggage::getFee).sum();
        long overweight = bags.stream().filter(g -> g.getFee() > 0).count();
        double avgWeight = bags.stream().mapToDouble(Baggage::getWeightKg).average().orElse(0);

        Map<TravelClass, Double> byClass = bags.stream()
                .filter(g -> bookingById.containsKey(g.getBookingId()))
                .collect(Collectors.groupingBy(g -> bookingById.get(g.getBookingId()).getTravelClass(),
                        () -> new TreeMap<>(), Collectors.summingDouble(Baggage::getFee)));

        StringBuilder sb = new StringBuilder("--- Baggage fees ---\n");
        sb.append(String.format("  Bags checked in (active) : %d%n", bags.size()));
        sb.append(String.format("  Overweight bags          : %d%n", overweight));
        sb.append(String.format("  Average bag weight       : %.1f kg%n", avgWeight));
        sb.append(String.format("  Total baggage fees       : Rs %,.2f%n", totalFees));
        byClass.forEach((cls, fee) -> sb.append(String.format("    %-9s Rs %,.2f%n", cls, fee)));
        return sb.toString().trim();
    }

    /** Top spenders; skip/limit allow simple "paging" (page 0 = first N). */
    public String topPassengers(int skip, int limit) {
        Map<Integer, Passenger> byId = passengers.findAll().stream()
                .collect(Collectors.toMap(Passenger::getId, p -> p));
        Map<Integer, Double> spend = confirmed().stream()
                .collect(Collectors.groupingBy(Booking::getPassengerId, Collectors.summingDouble(Booking::getTotal)));
        StringBuilder sb = new StringBuilder("--- Top passengers by spend ---\n");
        spend.entrySet().stream()
                .sorted(Map.Entry.<Integer, Double>comparingByValue().reversed())
                .skip(skip)
                .limit(limit)
                .forEach(e -> sb.append(String.format("  %-22s Rs %,12.2f%n",
                        byId.get(e.getKey()).getName(), e.getValue())));
        return sb.toString().trim();
    }

    public String heaviestBags(int n) {
        StringBuilder sb = new StringBuilder("--- Heaviest bags ---\n");
        bookings.findAllBaggage().stream()
                .filter(g -> g.getStatus() != BaggageStatus.CANCELLED)
                .sorted((a, b) -> Double.compare(b.getWeightKg(), a.getWeightKg()))
                .limit(n)
                .forEach(g -> sb.append("  ").append(g).append('\n'));
        return sb.toString().trim();
    }

    public String destinations() {
        String list = trips.findAll().stream()
                .map(Trip::getDestination)
                .distinct()
                .sorted()
                .collect(Collectors.joining(", "));
        return "--- Destinations served ---\n  " + list;
    }

    // ------------------------------------------------------------------ revenue / cancellation (groupingBy, partitioningBy)

    private static String route(Trip t) {
        return t.getOrigin() + " -> " + t.getDestination();
    }

    private Map<Integer, Trip> tripById() {
        return trips.findAll().stream().collect(Collectors.toMap(Trip::getId, t -> t));
    }

    public Report revenuePerRoute() {
        Map<Integer, Trip> tripById = tripById();
        Map<String, DoubleSummaryStatistics> byRoute = confirmed().stream()
                .collect(Collectors.groupingBy(b -> route(tripById.get(b.getTripId())), TreeMap::new,
                        Collectors.summarizingDouble(Booking::getTotal)));
        Report r = new Report("Revenue per route", "Route", "Bookings", "Revenue (Rs)");
        byRoute.forEach((route, st) -> r.row(route, st.getCount(), String.format("%.2f", st.getSum())));
        return r;
    }

    public Report classRevenue() {
        Map<TravelClass, DoubleSummaryStatistics> byClass = confirmed().stream()
                .collect(Collectors.groupingBy(Booking::getTravelClass, TreeMap::new,
                        Collectors.summarizingDouble(Booking::getTotal)));
        Map<TravelClass, Double> bagFees = confirmed().stream()
                .collect(Collectors.groupingBy(Booking::getTravelClass, TreeMap::new,
                        Collectors.summingDouble(Booking::getBaggageFee)));
        Report r = new Report("Class-wise revenue", "Class", "Bookings", "Fare (Rs)", "Baggage (Rs)", "Total (Rs)");
        byClass.forEach((cls, st) -> r.row(cls, st.getCount(), String.format("%.2f", st.getSum() - bagFees.get(cls)),
                String.format("%.2f", bagFees.get(cls)), String.format("%.2f", st.getSum())));
        return r;
    }

    /** Cancelled vs kept bookings overall and per route, using partitioningBy. */
    public Report cancellationRate() {
        Map<Integer, Trip> tripById = tripById();
        List<Booking> all = bookings.findAll();
        Report r = new Report("Cancellation rate", "Route", "Cancelled", "Kept", "Rate %");
        Map<String, Map<Boolean, Long>> byRoute = all.stream()
                .collect(Collectors.groupingBy(b -> route(tripById.get(b.getTripId())), TreeMap::new,
                        Collectors.partitioningBy(b -> b.getStatus() == BookingStatus.CANCELLED, Collectors.counting())));
        byRoute.forEach((route, p) -> r.row(route, p.get(true), p.get(false), rate(p.get(true), p.get(false))));
        Map<Boolean, Long> total = all.stream()
                .collect(Collectors.partitioningBy(b -> b.getStatus() == BookingStatus.CANCELLED, Collectors.counting()));
        r.row("ALL ROUTES", total.get(true), total.get(false), rate(total.get(true), total.get(false)));
        return r;
    }

    private static String rate(long cancelled, long kept) {
        long all = cancelled + kept;
        return all == 0 ? "0.0" : String.format("%.1f", 100.0 * cancelled / all);
    }

    // ------------------------------------------------------------------ manifests

    public Report passengerManifest(int tripId) {
        Trip t = trips.findById(tripId).orElseThrow(() -> new NotFoundException("No trip with id " + tripId));
        Map<Integer, Passenger> byId = passengers.findAll().stream().collect(Collectors.toMap(Passenger::getId, p -> p));
        Map<Integer, Long> bagCount = bookings.findAllBaggage().stream()
                .filter(g -> g.getStatus() != BaggageStatus.CANCELLED)
                .collect(Collectors.groupingBy(Baggage::getBookingId, Collectors.counting()));
        Report r = new Report("Passenger manifest " + t.getFlightNo() + " " + route(t) + " "
                + t.getDeparture().format(Trip.DISPLAY), "Seat", "Class", "Passenger", "Passport", "Status", "Bags");
        confirmed().stream().filter(b -> b.getTripId() == tripId)
                .sorted(Comparator.comparingInt(Booking::getSeatNo))
                .forEach(b -> r.row(b.getSeatNo(), b.getTravelClass(), byId.get(b.getPassengerId()).getName(),
                        byId.get(b.getPassengerId()).getPassportNo(), b.getStatus(), bagCount.getOrDefault(b.getId(), 0L)));
        return r;
    }

    public Report baggageManifest(int tripId) {
        Trip t = trips.findById(tripId).orElseThrow(() -> new NotFoundException("No trip with id " + tripId));
        Map<Integer, Passenger> byId = passengers.findAll().stream().collect(Collectors.toMap(Passenger::getId, p -> p));
        Map<Integer, Booking> onTrip = confirmed().stream().filter(b -> b.getTripId() == tripId)
                .collect(Collectors.toMap(Booking::getId, b -> b));
        Report r = new Report("Baggage manifest " + t.getFlightNo() + " " + route(t), "Tag", "Seat", "Passenger",
                "Weight kg", "Status", "Special item", "Prepaid");
        bookings.findAllBaggage().stream()
                .filter(g -> onTrip.containsKey(g.getBookingId()) && g.getStatus() != BaggageStatus.CANCELLED)
                .forEach(g -> {
                    Booking b = onTrip.get(g.getBookingId());
                    r.row(g.getTagNo(), b.getSeatNo(), byId.get(b.getPassengerId()).getName(),
                            String.format("%.1f", g.getWeightKg()), g.getStatus(), g.getSpecialItem(), g.isPrepaid() ? "yes" : "no");
                });
        return r;
    }

    // ------------------------------------------------------------------ export

    /** Writes every report to dir: summary reports as .txt / .csv, and one manifest pair per trip. Returns the paths. */
    public List<String> exportAll(String dir) {
        List<String> files = new ArrayList<>();
        files.add(TicketExporter.writeText(dir + "/revenue_per_trip.txt", revenueReport()));
        files.add(TicketExporter.writeText(dir + "/occupancy.txt", occupancyReport()));
        files.add(TicketExporter.writeText(dir + "/baggage_fees.txt", baggageFeeReport()));
        files.add(TicketExporter.writeText(dir + "/top_passengers.txt", topPassengers(0, 10)));
        files.add(TicketExporter.writeText(dir + "/heaviest_bags.txt", heaviestBags(10)));
        files.add(TicketExporter.writeText(dir + "/destinations.txt", destinations()));
        files.add(TicketExporter.writeText(dir + "/revenue_per_route.csv", revenuePerRoute().toCsv()));
        files.add(TicketExporter.writeText(dir + "/class_revenue.csv", classRevenue().toCsv()));
        files.add(TicketExporter.writeText(dir + "/cancellation_rate.csv", cancellationRate().toCsv()));
        for (Trip t : trips.findAll()) {
            files.add(TicketExporter.writeText(dir + "/passenger_manifest_" + t.getFlightNo() + "_" + t.getId() + ".csv",
                    passengerManifest(t.getId()).toCsv()));
            files.add(TicketExporter.writeText(dir + "/baggage_manifest_" + t.getFlightNo() + "_" + t.getId() + ".csv",
                    baggageManifest(t.getId()).toCsv()));
        }
        return files;
    }
}
