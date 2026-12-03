import React, { createContext, useState, useEffect, useContext } from 'react';

const CartContext = createContext();

export const useCart = () => useContext(CartContext);

export const CartProvider = ({ children }) => {
  const [cartItems, setCartItems] = useState(() => {
    const localData = localStorage.getItem('cart');
    return localData ? JSON.parse(localData) : [];
  });

  useEffect(() => {
    localStorage.setItem('cart', JSON.stringify(cartItems));
  }, [cartItems]);

  const addToCart = (product) => {
    setCartItems((prev) => [...prev, product]);
  };

  const removeFromCart = (id) => {
    setCartItems((prev) => prev.filter(item => item.id !== id));
  };
  const removeCouponFromItem = (id) => {
    setCartItems((prev) =>
      prev.map((item) => {
        if (item.id === id && item.couponCode) {
          // %20 indirimli fiyatı 0.80'e bölerek orijinal fiyatına geri döndür
          const originalPrice = Number((item.price / 0.80).toFixed(2));
          return { ...item, price: originalPrice, couponCode: null };
        }
        return item;
      })
    );
  };
  const syncItemPrices = (updatedPricesMap) => {
    let priceChanged = false;
    setCartItems((prev) =>
      prev.map((item) => {
        const latestUnitPrice = updatedPricesMap[item.eventId];
        if (latestUnitPrice !== undefined) {
          const expectedTotal = Number(
            (item.quantity * latestUnitPrice * (item.couponCode ? 0.80 : 1)).toFixed(2)
          );
          if (expectedTotal !== item.price) {
            priceChanged = true;
            return { ...item, price: expectedTotal };
          }
        }
        return item;
      })
    );
    return priceChanged;
  };

  const clearCart = () => {
    setCartItems([]);
  };

  const totalPrice = cartItems.reduce((acc, item) => acc + item.price, 0);

  return (
    <CartContext.Provider value={{ cartItems, addToCart, removeFromCart, clearCart, totalPrice,removeCouponFromItem,syncItemPrices }}>
      {children}
    </CartContext.Provider>
  );
  };