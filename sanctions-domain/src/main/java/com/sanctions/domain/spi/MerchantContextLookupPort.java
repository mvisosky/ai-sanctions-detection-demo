package com.sanctions.domain.spi;

import java.util.UUID;

public interface MerchantContextLookupPort {
    MerchantOrderContext getMerchantContext(UUID merchantId, String externalOrderId, String email, String checkoutIp);

    record MerchantOrderContext(
            UUID merchantId,
            String externalOrderId,
            int priorOrderCount,
            int accountAgeDays,
            String ipCountryIso,
            String ipRegion,
            String emailDomain,
            int emailDomainAgeDays,
            int priorChargebacks
    ) {}
}
