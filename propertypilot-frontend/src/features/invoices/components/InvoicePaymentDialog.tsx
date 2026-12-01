import { Alert, Button, Dialog, DialogActions, DialogContent, DialogTitle, FormControl, InputLabel, MenuItem, Select, Stack, TextField } from '@mui/material';
import { Controller, useForm } from 'react-hook-form';
import { zodResolver } from '@hookform/resolvers/zod';
import { z } from 'zod';
import { useRecordInvoicePayment } from '../hooks/useInvoices';
import { useEffect, useState } from 'react';

const schema = z.object({
  amount: z.coerce.number().positive('Enter a payment amount.'),
  paymentMethod: z.enum(['CASH', 'UPI', 'BANK_TRANSFER', 'CARD', 'CHEQUE']),
  remarks: z.string().max(500),
});
type Values = z.input<typeof schema>;

interface InvoicePaymentDialogProps {
  open: boolean;
  invoiceId: string;
  amount: number;
  onClose: () => void;
  onSuccess: () => void;
}

export default function InvoicePaymentDialog({ open, invoiceId, amount, onClose, onSuccess }: InvoicePaymentDialogProps) {
  const mutation = useRecordInvoicePayment(invoiceId);
  const { control, register, handleSubmit, watch, formState: { errors } } = useForm<Values>({
    resolver: zodResolver(schema),
    defaultValues: { amount, paymentMethod: 'UPI', remarks: '' },
  });
  const paymentAmount = watch('amount');
  const [idempotencyKey, setIdempotencyKey] = useState(() => getOrCreateIdempotencyKey(invoiceId, amount));
  useEffect(() => {
    if (open && Number(paymentAmount) > 0) {
      setIdempotencyKey(getOrCreateIdempotencyKey(invoiceId, Number(paymentAmount)));
    }
  }, [open, invoiceId, paymentAmount]);

  const submit = handleSubmit(async (value) => {
    try {
      const payment = await mutation.mutateAsync({
        amount: Number(value.amount),
        paymentMethod: value.paymentMethod,
        idempotencyKey,
        remarks: value.remarks || undefined,
      });
      if (!payment.checkoutUrl) throw new Error('Payment provider did not return a checkout URL.');
      const checkoutUrl = new URL(payment.checkoutUrl);
      if (checkoutUrl.protocol !== 'https:') throw new Error('Payment provider returned an unsafe checkout URL.');
      // Reuse this key on return/retry so the server resumes the same provider intent.
      window.location.assign(checkoutUrl.toString());
      onSuccess();
    } catch {
      // The API error is shown in the dialog.
    }
  });

  return <Dialog open={open} onClose={onClose} fullWidth maxWidth="sm">
    <DialogTitle>Register payment for settlement</DialogTitle>
    <DialogContent>
      <Stack spacing={2} sx={{ pt: 1 }}>
        <Alert severity="info">A provider checkout is created for this amount. The invoice changes only after signed provider settlement is verified. Outstanding balance: {amount.toLocaleString()}.</Alert>
        {mutation.error && <Alert severity="error">{mutation.error instanceof Error ? mutation.error.message : 'Payment could not be registered.'}</Alert>}
        <TextField type="number" label="Amount" {...register('amount')} error={Boolean(errors.amount)} helperText={errors.amount?.message} inputProps={{ min: 0.01, step: 0.01 }} />
        <Controller name="paymentMethod" control={control} render={({ field }) => <FormControl fullWidth>
          <InputLabel id="payment-method-label">Payment method</InputLabel>
          <Select {...field} labelId="payment-method-label" label="Payment method">
            {['CASH', 'UPI', 'BANK_TRANSFER', 'CARD', 'CHEQUE'].map((method) => <MenuItem key={method} value={method}>{method.replaceAll('_', ' ')}</MenuItem>)}
          </Select>
        </FormControl>} />
        <TextField label="Remarks" multiline minRows={2} {...register('remarks')} />
      </Stack>
    </DialogContent>
    <DialogActions>
      <Button onClick={onClose}>Cancel</Button>
      <Button variant="contained" onClick={() => void submit()} disabled={mutation.isPending}>Register pending payment</Button>
    </DialogActions>
  </Dialog>;
}

function getOrCreateIdempotencyKey(invoiceId: string, amount: number): string {
  const storageKey = `propertypilot:payment-intent:${invoiceId}:${amount.toFixed(2)}`;
  const existing = window.sessionStorage.getItem(storageKey);
  if (existing) return existing;
  const created = crypto.randomUUID();
  window.sessionStorage.setItem(storageKey, created);
  return created;
}
