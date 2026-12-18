package lovable_clone.service.impl;

import lombok.RequiredArgsConstructor;
import lovable_clone.dto.subscription.PlanLimitResponse;
import lovable_clone.dto.subscription.PlanResponse;
import lovable_clone.dto.subscription.SubscriptionResponse;
import lovable_clone.dto.subscription.UsageTodayResponse;
import lovable_clone.entity.UsageLog;
import lovable_clone.repository.UsageLogRepository;
import lovable_clone.security.AuthUtil;
import lovable_clone.service.SubscriptionService;
import lovable_clone.service.UsageService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;

@RequiredArgsConstructor
@Service
public class UsageServiceImpl implements UsageService {
    private final UsageLogRepository usageLogRepository;
    private final AuthUtil authUtil;
    private final SubscriptionService subscriptionService;

    // Daily token allowance for users without an active (Stripe) subscription
    @Value("${usage.free-tier-tokens-per-day:100000}")
    private int freeTierTokensPerDay;


    @Override
    public void recordTokenUsage(Long userId, int actualTokens) {
        LocalDate today = LocalDate.now();

        UsageLog todayLog = usageLogRepository.findByUserIdAndDate(userId, today).
                orElseGet(() -> createNewDailyLog(userId, today));

        todayLog.setTokensUsed(todayLog.getTokensUsed() + actualTokens);
        usageLogRepository.save(todayLog);
    }

    @Override
    public void checkDailyTokensUsage() {
        Long userId = authUtil.getCurrentUserId();
        SubscriptionResponse subscriptionResponse = subscriptionService.getCurrentSubscription();
        PlanResponse plan = subscriptionResponse.plan();

        LocalDate today = LocalDate.now();

        UsageLog todayLog = usageLogRepository.findByUserIdAndDate(userId, today).
                orElseGet(() -> createNewDailyLog(userId, today));

        if(plan != null && Boolean.TRUE.equals(plan.unlimitedAi())) return;

        int currentUsage = todayLog.getTokensUsed();
        int limit = (plan != null && plan.maxTokensPerDay() != null) ? plan.maxTokensPerDay() : freeTierTokensPerDay;

        if(currentUsage >=  limit) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "Daily limit reached, Upgrade now");
        }

    }

    private UsageLog createNewDailyLog(Long userId, LocalDate date) {
        UsageLog newLog = UsageLog.builder()
                .userId(userId)
                .date(date)
                .tokensUsed(0)
                .build();
        return usageLogRepository.save(newLog);
    }
}
