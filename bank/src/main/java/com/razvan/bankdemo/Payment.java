package com.razvan.bankdemo;

/** A transfer as the user sees it (or as the bank receives it, when malware changes it). */
final class Payment {
    final String payee;
    final String iban;
    final double amount;
    final String currency;
    final String reference;

    Payment(String payee, String iban, double amount, String currency, String reference) {
        this.payee = payee;
        this.iban = iban;
        this.amount = amount;
        this.currency = currency;
        this.reference = reference;
    }
}
