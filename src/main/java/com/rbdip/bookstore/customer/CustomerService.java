package com.rbdip.bookstore.customer;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Service
public class CustomerService {
    private final CustomerRepository customerRepository;

    public CustomerService(CustomerRepository customerRepository) {
        this.customerRepository = customerRepository;
    }

    @Transactional
    public Customer findOrRegistryByPhone(String phone, String fullName, String address) {
        return customerRepository.findByPhone(phone)
                .orElseGet(() -> customerRepository.save(createCustomer(fullName, address, phone)));
    }

    private Customer createCustomer(String fullName, String address, String phone) {
        String[] splittedName = fullName.split(" ");
        String firstName = splittedName[1];
        String lastName = splittedName[0];
        return new Customer(null, firstName, lastName, address, phone);
    }
}
