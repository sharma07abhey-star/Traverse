package ticketing.ui;

import ticketing.concurrent.BaggageProcessor;
import ticketing.jdbc.DbConnection;
import ticketing.jdbc.JdbcAuditRepository;
import ticketing.jdbc.JdbcBookingRepository;
import ticketing.jdbc.JdbcPassengerRepository;
import ticketing.jdbc.JdbcPaymentRepository;
import ticketing.jdbc.JdbcTripRepository;
import ticketing.jdbc.SchemaInitializer;
import ticketing.model.Passenger;
import ticketing.model.Payment;
import ticketing.model.Trip;
import ticketing.repository.BookingRepository;
import ticketing.repository.InMemoryBookingRepository;
import ticketing.repository.InMemoryRepository;
import ticketing.repository.Repository;
import ticketing.service.AuditLog;
import ticketing.service.AuditStore;
import ticketing.service.AuthService;
import ticketing.service.BaggageService;
import ticketing.service.BookingService;
import ticketing.service.CheckInService;
import ticketing.service.PassengerService;
import ticketing.service.PaymentService;
import ticketing.service.PricingEngine;
import ticketing.service.ReportService;
import ticketing.service.TripService;

/**
 * Wires everything together (repositories -> services -> baggage processor).
 * Tries JDBC/MySQL first; if the driver jar or server is missing it falls back to the collection-based store.
 */
public class AppContext {
    public static final String DB_CONFIG = "db.properties";
    private static final int LOADER_THREADS = 3;

    public final String mode;
    public final boolean usingJdbc;
    public final PassengerService passengerService;
    public final TripService tripService;
    public final BookingService bookingService;
    public final PaymentService paymentService;
    public final AuthService authService;
    public final AuditLog audit;
    public final PricingEngine pricing;
    public final CheckInService checkInService;
    public final BaggageService baggageService;
    public final ReportService reportService;
    public final BaggageProcessor baggageProcessor;

    private AppContext(String mode, boolean usingJdbc, Repository<Passenger> passengers, Repository<Trip> trips,
                       BookingRepository bookings, Repository<Payment> payments, AuditStore auditStore,
                       long loadDelayMillis) {
        this.mode = mode;
        this.usingJdbc = usingJdbc;
        this.audit = new AuditLog("logs/app.log", auditStore);
        this.pricing = new PricingEngine();
        this.baggageProcessor = new BaggageProcessor(bookings, 20, LOADER_THREADS, loadDelayMillis, false);
        this.passengerService = new PassengerService(passengers, bookings);
        this.tripService = new TripService(trips, bookings);
        this.bookingService = new BookingService(passengers, trips, bookings, baggageProcessor, pricing, audit);
        this.paymentService = new PaymentService(payments, bookingService, tripService, audit);
        this.checkInService = new CheckInService(bookings, bookingService, tripService, passengerService,
                paymentService, audit);
        this.baggageService = new BaggageService(bookings, baggageProcessor, audit);
        this.authService = new AuthService("data/users.csv", audit);
        this.reportService = new ReportService(passengers, trips, bookings);
    }

    public static AppContext create(boolean forceMemory) {
        long delay = 150;       // milliseconds a bag "takes" to be loaded, so the queue is visible
        if (!forceMemory) {
            try {
                DbConnection db = DbConnection.fromProperties(DB_CONFIG);
                SchemaInitializer.init(db);                    // fails here if no driver / MySQL not running
                return new AppContext("JDBC / MySQL (" + db.getUrl().split("\\?")[0] + ")", true,
                        new JdbcPassengerRepository(db), new JdbcTripRepository(db),
                        new JdbcBookingRepository(db), new JdbcPaymentRepository(db), new JdbcAuditRepository(db), delay);
            } catch (Exception e) {
                System.out.println("[info] JDBC database not available (" + firstLine(e.getMessage()) + ").");
                System.out.println("[info] Start MySQL, check db.properties and put the MySQL connector jar in lib/.");
                System.out.println("[info] Falling back to in-memory mode for now.");
            }
        }
        InMemoryRepository<Payment> payments = new InMemoryRepository<>();
        return new AppContext("IN-MEMORY collections (data is lost on exit)", false,
                new InMemoryRepository<Passenger>(), new InMemoryRepository<Trip>(),
                new InMemoryBookingRepository(payments), payments, null, delay);
    }

    private static String firstLine(String s) {
        if (s == null) {
            return "unknown error";
        }
        int i = s.indexOf('\n');
        return i < 0 ? s : s.substring(0, i);
    }

    public void shutdown() {
        baggageProcessor.awaitIdle();
        baggageProcessor.shutdown();
    }
}
