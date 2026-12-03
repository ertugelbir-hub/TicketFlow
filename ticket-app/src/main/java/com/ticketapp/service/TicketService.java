package com.ticketapp.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketapp.dto.PurchaseRequest;
import com.ticketapp.dto.TicketNotificationEvent;
import com.ticketapp.entity.Event;
import com.ticketapp.entity.Seat;
import com.ticketapp.entity.Ticket;
import com.ticketapp.entity.User;
import com.ticketapp.exception.ErrorMessages;
import com.ticketapp.exception.ResourceNotFoundException;
import com.ticketapp.repository.EventRepository;
import com.ticketapp.repository.SeatRepository;
import com.ticketapp.repository.TicketRepository;
import com.ticketapp.repository.UserRepository;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.cache.annotation.Caching;

import java.time.LocalDateTime;
import java.util.List;


@Service
public class TicketService {

    private final EventRepository eventRepo;
    private final TicketRepository ticketRepo;
    private final UserRepository userRepo;
    private final NotificationProducer notificationProducer;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final SeatRepository seatRepo;
    private final SimpMessagingTemplate messagingTemplate;

    public TicketService(EventRepository eventRepo,
                         TicketRepository ticketRepo,
                         UserRepository userRepo,
                         NotificationProducer notificationProducer,
                         SeatRepository seatRepo,
                         SimpMessagingTemplate messagingTemplate) {
        this.eventRepo = eventRepo;
        this.ticketRepo = ticketRepo;
        this.userRepo = userRepo;
        this.notificationProducer = notificationProducer;
        this.seatRepo = seatRepo;
        this.messagingTemplate = messagingTemplate;
    }

    /** Kaç defa tekrar denesin? */
    private static final int MAX_RETRY = 3;

    @Transactional
    @Caching(evict = {
    @CacheEvict(value = "sales_reports", key = "#r.eventId"),
    @CacheEvict(value = "events", allEntries = true)
    })
    public Ticket purchase(PurchaseRequest r, String username) {
        // 1) quantity validation
        if (r.quantity <= 0) {
            throw new RuntimeException(ErrorMessages.INVALID_QUANTITY);
        }

        // 2) Kullanıcıyı bul
        User user = userRepo.findByUsername(username)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorMessages.USER_NOT_FOUND));

        // 3) Event'i bul
        Event e = eventRepo.findById(r.eventId)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorMessages.EVENT_NOT_FOUND));

        java.math.BigDecimal finalPrice = e.getPrice();
        // Eğer kupon kodu "YILBASI" ise %20 indir
        if ("YILBASI".equals(r.couponCode)) {
            finalPrice = finalPrice.multiply(java.math.BigDecimal.valueOf(0.80));
            /*System.out.println("YILBAŞI İNDİRİMİ UYGULANDI! Yeni Fiyat: " + finalPrice);*/
        }

        // 1. Durum: Eğer "YILBASI" kuponu kullanılıyorsa sınır 2'dir.
        if (r.couponCode != null && !r.couponCode.isEmpty()) {
            if (r.quantity > 2) {
                throw new RuntimeException("🏷️ İndirim kuponu ile en fazla 2 bilet alabilirsiniz!");
            }
        }
        // 2. Durum: Kupon yoksa veya başka bir kodsa sınır 6'dır.
        else {
            if (r.quantity > 6) {
                throw new RuntimeException("✋ Tek seferde en fazla 6 bilet alabilirsiniz!");
            }
        }

        // KOLTUK KONTROLLERİ
        if (r.seatIds == null || r.seatIds.isEmpty()) {
            throw new RuntimeException("Lütfen koltuk seçiniz.");
        }

        // 3) Optimistic locking
        for (int attempt = 1; attempt <= MAX_RETRY; attempt++) {
            try {
                // Güncel veriyi çekelim
                List<Seat> selectedSeats = seatRepo.findAllById(r.seatIds);

                if (selectedSeats.size() != r.seatIds.size()) {
                    throw new RuntimeException("Seçilen bazı koltuklar bulunamadı.");
                }

                // Koltuklar dolu mu kontrol et?
                for (Seat seat : selectedSeats) {
                    if (seat.isSold()) {
                        throw new RuntimeException("Koltuk " + seat.getRowName() + seat.getSeatNumber() + " maalesef dolu! 😔");
                    }
                }

                /** SATIŞ İŞLEMİ */


                // B) Bileti Oluştur
                Ticket t = new Ticket();
                t.setEvent(e);
                t.setPrice(finalPrice);
                t.setUsername(username);
                t.setQuantity(r.seatIds.size());
                t.setCreatedAt(LocalDateTime.now());


                Ticket savedTicket = ticketRepo.save(t);

                // 3. Koltukları dolu yap ve bu bilete (savedTicket) bağla
                for (Seat seat : selectedSeats) {
                    seat.setSold(true);
                    seat.setTicket(savedTicket); 
                    seat.setHoldExpiresAt(null);
                }
                seatRepo.saveAll(selectedSeats);
                try {
                    messagingTemplate.convertAndSend("/topic/events/" + e.getId() + "/seats", selectedSeats);
                } catch (Exception ex) {
                    System.err.println("Socket mesajı gönderilemedi: " + ex.getMessage());
                }

                // KAFKA BİLDİRİM KISMI
                try {
                    // İstatistikleri hesapla
                    int totalSold = ticketRepo.sumQuantityByEventId(e.getId());
                    int remainingSeats = Math.max(0, e.getTotalSeats() - totalSold);

                    LocalDateTime yesterday = LocalDateTime.now().minusHours(24);
                    int sold24h = ticketRepo.sumQuantityByEventIdBetweenPurchase(e.getId(), yesterday, LocalDateTime.now());

                    // DTO nesnesini oluştur
                    TicketNotificationEvent notificationEvent = new TicketNotificationEvent(
                            savedTicket.getId(),
                            e.getId(),
                            username,
                            e.getTitle(),
                            r.quantity,
                            finalPrice.multiply(java.math.BigDecimal.valueOf(r.quantity)),
                            user.getEmail(),
                            remainingSeats,
                            sold24h
                    );

                    notificationProducer.sendNotification(notificationEvent);

                } catch (Exception ex) {
                    // Kafka hatası olsa bile bilet satışı iptal olmasın, sadece logla.
                    System.err.println("Kafka bildirim hatası: " + ex.getMessage());
                    ex.printStackTrace();
                }
                checkDynamicPricing(e, r.seatIds.size());
                return savedTicket;



            } catch (OptimisticLockingFailureException ex) {
                // Versiyon çakışması olursa tekrar dene
                if (attempt == MAX_RETRY) {
                    throw new RuntimeException(ErrorMessages.RETRY_FAILED);
                }
                try {
                    Thread.sleep(100L * attempt);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }


        throw new RuntimeException(ErrorMessages.PURCHASE_FAILED);

    }




    public List<Ticket> listAll() {
        return ticketRepo.findAll();
    }

    public List<Ticket> listByUsername(String username) {
        return ticketRepo.findByUsername(username);
    }
    @Caching(evict = {
    @CacheEvict(value = "sales_reports", allEntries = true),
    @CacheEvict(value = "events", allEntries = true)
    })
    @Transactional    
    public void cancel(Long ticketId, String username) {
        Ticket t = ticketRepo.findById(ticketId)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorMessages.TICKET_NOT_FOUND));
        boolean owner = t.getUsername().equalsIgnoreCase(username);

        // Kullanıcının yetkilerinde ROLE_ADMIN var mı?
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean admin = auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));

        if (!owner && !admin) {
            throw new RuntimeException(ErrorMessages.TICKET_CANCEL_FORBIDDEN);
        }

        // totalSeats'i değiştirmiyoruz; satış sum(quantity) ile hesaplanıyor.
        List<Seat> bookedSeats = seatRepo.findByTicketId(ticketId);        
        for (Seat seat : bookedSeats) {
            seat.setSold(false);
            seat.setTicket(null);
            seat.setHoldExpiresAt(null);
        }
        seatRepo.saveAll(bookedSeats);

        if (!bookedSeats.isEmpty()) {
            try {
                messagingTemplate.convertAndSend("/topic/events/" + t.getEvent().getId() + "/seats", bookedSeats);                 
            } catch (Exception ex) {
                System.err.println("Socket mesajı gönderilemedi: " + ex.getMessage());
            }
        }
        ticketRepo.delete(t);    
          
       Event event = t.getEvent();
        int remainingSold = ticketRepo.sumQuantityByEventId(event.getId());
        int previousSold = remainingSold + t.getQuantity();       
            // İade sonrası %80'in altına düştüyse, %80 ve üzerinde kaç kademe zamlandıysa hepsini geri al
            int thresholdSeats = (int) Math.ceil(event.getTotalSeats() * 0.80);
            if (previousSold >= thresholdSeats) {
            int effectiveEnd = Math.max(remainingSold, thresholdSeats - 1);
            int stepsToRevert = previousSold - effectiveEnd;
            if (stepsToRevert > 0) {
                java.math.BigDecimal updatedPrice = event.getPrice();
                for (int i = 0; i < stepsToRevert; i++) {
                    updatedPrice = updatedPrice.divide(java.math.BigDecimal.valueOf(1.10), 2, java.math.RoundingMode.HALF_UP);
                }
                event.setPrice(updatedPrice);
                eventRepo.save(event);

            try {
                messagingTemplate.convertAndSend(
                        "/topic/sales",
                        java.util.Map.of("type", "PRICE_UPDATED", "eventId", event.getId(), "price", updatedPrice)
                );
            } catch (Exception ex) {
                System.err.println("İade fiyat socket mesajı gönderilemedi: " + ex.getMessage());
            }
        }
    }
    }
    // DİNAMİK FİYATLANDIRMA
    private void checkDynamicPricing(Event event, int addedSeats) {
        //  Şu ana kadar o etkinlik için satılan bilet sayısını bul
        int totalSold = ticketRepo.sumQuantityByEventId(event.getId());
        int previousSold = totalSold - addedSeats;
        int thresholdSeats = (int) Math.ceil(event.getTotalSeats() * 0.80);

        if (totalSold >= thresholdSeats) {
            int effectiveStart = Math.max(previousSold, thresholdSeats - 1);
            int stepsToIncrease = totalSold - effectiveStart;

            if (stepsToIncrease > 0) {
                java.math.BigDecimal newPrice = event.getPrice();
                for (int i = 0; i < stepsToIncrease; i++) {
                    newPrice = newPrice.multiply(java.math.BigDecimal.valueOf(1.10))
                            .setScale(2, java.math.RoundingMode.HALF_UP);
                }
                event.setPrice(newPrice);
                eventRepo.save(event);
        try {
            messagingTemplate.convertAndSend(
                "/topic/sales",
                java.util.Map.of("type", "PRICE_UPDATED", "eventId", event.getId(), "price", newPrice)
            );
        } catch (Exception ex) {
            System.err.println("Zam socket mesajı gönderilemedi: " + ex.getMessage());
        }
    }
 }
 }
    
    public List<Ticket> myTickets(String username) {
        return ticketRepo.findByUsername(username);
    }
}
