"use client";

type Props = {
  open: boolean;
  onClose: () => void;
  title: string;
  description: string;
};

export function AlertModal({ open, onClose, title, description }: Props) {
  if (!open) {
    return null;
  }
  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/40" role="dialog" aria-modal="true">
      <div className="w-80 rounded-xl bg-white p-6 shadow-lg">
        <h2 className="mb-2 text-lg font-semibold">{title}</h2>
        <p className="mb-6 text-sm text-gray-600">{description}</p>
        <button className="w-full rounded-lg bg-blue-600 py-2 text-white" onClick={onClose}>
          확인
        </button>
      </div>
    </div>
  );
}
