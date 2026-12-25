-- Whether the address's BIP-353 record passes DNSSEC the way payers check it. NULL: not
-- checked yet, or the check could not finish.
ALTER TABLE ln_addresses ADD COLUMN bip353_signed BOOLEAN;
